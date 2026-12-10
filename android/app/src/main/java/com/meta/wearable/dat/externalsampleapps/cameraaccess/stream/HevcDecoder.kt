/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This source code is licensed under the license found in the
 * LICENSE file in the root directory of this source tree.
 */

// HevcDecoder - On-device HEVC decode for the live preview
//
// Decodes the compressed HEVC frames delivered by the DAT SDK and renders them directly
// to a Surface via MediaCodec. Each SDK access unit is submitted exactly once;
// parameter-set caching excludes picture NALs. Teardown is serialized on the codec Handler.

package com.meta.wearable.dat.externalsampleapps.cameraaccess.stream

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue

class HevcDecoder {

  companion object {
    private const val TAG = "HevcDecoder"
    private const val DATA_QUEUE_CAPACITY = 100
    // Hardware HEVC decoders that corrupt this stream into fragments/trash; the SDK's own decoder
    // skips them too. Prefer a software decoder instead (see createHevcDecoder).
    private val BLOCKED_DECODERS = setOf("OMX.Exynos.hevc.dec", "c2.mtk.hevc.decoder")
  }

  private class DecoderFrame(
      val data: ByteBuffer,
      val offset: Int = 0,
      val size: Int = data.remaining(),
      val presentationTimeUs: Long = 0L,
      val isKeyFrame: Boolean = false,
      val isConfigFrame: Boolean = false,
  ) {
    val flags: Int
      get() {
        var bitmask = 0
        if (isKeyFrame) bitmask = bitmask or MediaCodec.BUFFER_FLAG_KEY_FRAME
        if (isConfigFrame) bitmask = bitmask or MediaCodec.BUFFER_FLAG_CODEC_CONFIG
        return bitmask
      }
  }

  // These references are torn down from stop() on the caller thread while MediaCodec callbacks may
  // still fire on the decoder thread. @Volatile is sufficient: each is a single reference assigned
  // on setup and nulled on teardown — no compound state, only publication visibility.
  @Volatile private var decoder: MediaCodec? = null
  @Volatile private var decoderThread: HandlerThread? = null
  private val incomingDataQueue = LinkedBlockingQueue<DecoderFrame>(DATA_QUEUE_CAPACITY)

  // Input buffers the codec has offered that no frame has filled yet. Locked because activation
  // and stop() clear it from outside the decoder thread: a codec reset invalidates every index.
  private val availableInputBuffers = ArrayDeque<Int>()
  @Volatile private var decoderHandler: Handler? = null
  private val feedRunnable = Runnable { feedInputBuffers() }

  @Volatile private var mediaFormat: MediaFormat? = null
  private val accessUnits = safety.media.HevcAccessUnit()
  @Volatile private var stopped = true
  @Volatile private var active = false
  @Volatile private var firstInputFrame = true
  @Volatile private var receivedKeyframe = false
  @Volatile private var outputSurface: Surface? = null

  @Synchronized
  fun start(width: Int, height: Int, surface: Surface) {
    check(stopped && decoder == null) { "Decoder already started" }
    stopped = false
    outputSurface = surface
    mediaFormat =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height).also { format
          ->
          format.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
          format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
          format.setInteger(MediaFormat.KEY_BIT_RATE, 750000)
        }
    try {
      ensureCodecsCreated()
    } catch (e: Exception) {
      Log.e(TAG, "Failed to create HEVC decoder: ${e.message}", e)
    }
  }

  @Synchronized
  fun decodeFrame(data: ByteArray, presentationTimeUs: Long) {
    if (stopped || data.isEmpty()) return
    val packets = try { accessUnits.plan(data, presentationTimeUs) } catch (_: IllegalArgumentException) {
      Log.e(TAG, "Malformed HEVC access unit rejected")
      return
    }
    if (packets.any { it.key }) { active = true; receivedKeyframe = true }
    if (!active) return
    for (packet in packets) {
      enqueuePrivate(DecoderFrame(ByteBuffer.wrap(packet.bytes), presentationTimeUs=packet.pts,
          isKeyFrame=packet.key, isConfigFrame=packet.config))
    }
  }

  @Synchronized
  fun stop() {
    safety.delivery.StreamPerformanceProbe.end()
    // Revoke callback access immediately. Codec release runs after in-flight callbacks
    // on their own Handler, rather than concurrently from the UI thread.
    stopped = true
    val codec = decoder
    val thread = decoderThread
    val handler = decoderHandler
    active = false
    decoderHandler = null
    decoder = null
    decoderThread = null
    incomingDataQueue.clear()
    synchronized(availableInputBuffers) { availableInputBuffers.clear() }
    firstInputFrame = true
    receivedKeyframe = false
    accessUnits.clear()
    outputSurface = null
    if (codec == null) return
    val release = Runnable {
      var released = false
      try {
        // This instance is discarded, never reconfigured. Release is the terminal
        // lifecycle transition; stop() would unnecessarily reset a disappearing
        // preview Surface and can fail while that Surface is being detached.
        codec.release()
        released = true
      } catch (e: Exception) {
        Log.e(TAG, "Decoder release failed", e)
      } finally {
        thread?.quitSafely()
        safety.delivery.StreamPerformanceProbe.decoderReleased(released)
      }
    }
    if (handler == null) release.run()
    else if (!handler.post(release)) {
      // A quitting looper must finish any current callback before fallback release.
      Thread({
        thread?.join(2000)
        if(thread?.isAlive != true) release.run()
        else Log.e(TAG,"Decoder teardown pending: callback thread did not finish")
      },"HevcDecoderRelease").start()
    }
  }

  // Mirrors SDK VideoDecoder's private enqueue(VideoFrame)
  private fun enqueuePrivate(frame: DecoderFrame) {
    if (!active) return
    if (!frame.isConfigFrame && !receivedKeyframe) return
    if (firstInputFrame) {
      firstInputFrame = false
      activateDecoder()
    }
    if (incomingDataQueue.remainingCapacity() == 0) {
      Log.w(TAG, "Decoder queue full")
      safety.delivery.StreamPerformanceProbe.overflow()
      active = false
      return
    }
    if (incomingDataQueue.offer(frame)) {
      safety.delivery.StreamPerformanceProbe.queue(incomingDataQueue.size)
      safety.delivery.StreamPerformanceProbe.submitted(frame.isConfigFrame)
      // An input buffer may already be waiting for this frame.
      decoderHandler?.post(feedRunnable)
    }
  }

  private fun ensureCodecsCreated() {
    if (decoder == null) {
      decoder = createHevcDecoder()
    }
  }

  // Prefer a software HEVC decoder
  private fun createHevcDecoder(): MediaCodec {
    val mime = MediaFormat.MIMETYPE_VIDEO_HEVC
    val softwareName =
        MediaCodecList(MediaCodecList.ALL_CODECS)
            .codecInfos
            .firstOrNull { info ->
              !info.isEncoder &&
                  info.isSoftwareOnly &&
                  info.name !in BLOCKED_DECODERS &&
                  info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            }
            ?.name
    return if (softwareName != null) {
      Log.d(TAG, "Using software HEVC decoder: $softwareName")
      MediaCodec.createByCodecName(softwareName)
    } else {
      Log.w(TAG, "No software HEVC decoder found; using platform default")
      MediaCodec.createDecoderByType(mime)
    }
  }

  private fun activateDecoder() {
    try {
      ensureCodecsCreated()
      decoder?.let { codec ->
        decoderThread?.quit()
        val thread = HandlerThread("HevcDecoderThread", Process.THREAD_PRIORITY_VIDEO)
        thread.start()
        decoderThread = thread
        synchronized(availableInputBuffers) { availableInputBuffers.clear() }
        val handler = Handler(thread.looper)
        decoderHandler = handler

        codec.reset()
        codec.configure(mediaFormat, outputSurface, null, 0)
        codec.setCallback(
            object : MediaCodec.Callback() {
              override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                if (codec !== decoder || decoderHandler == null) return
                synchronized(availableInputBuffers) { availableInputBuffers.addLast(index) }
                feedInputBuffers()
              }

              override fun onOutputBufferAvailable(
                  codec: MediaCodec,
                  index: Int,
                  info: MediaCodec.BufferInfo,
              ) {
                onOutputBuffer(codec, index, info)
              }

              override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                if (codec !== decoder) return
                Log.e(TAG, "Codec error: ${e.message}")
              }

              override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {}
            },
            // Deliver MediaCodec callbacks on our own decoder thread.
            handler,
        )
        safety.delivery.StreamPerformanceProbe.codec(codec.name)
        codec.setOnFrameRenderedListener({ _, pts, nanoTime -> safety.delivery.StreamPerformanceProbe.rendered(pts,nanoTime) },handler)
        codec.start()
      }
    } catch (e: MediaCodec.CodecException) {
      Log.e(TAG, "Decoder activation codec exception: ${e.message}", e)
    } catch (e: Throwable) {
      Log.e(TAG, "Decoder activation exception: ${e.message}", e)
    }
  }

  /**
   * Pairs queued frames with free input buffers until either runs out, without ever waiting for
   * one. The codec delivers decoded output on this same thread, so blocking here would hold every
   * decoded frame back until the next frame arrived. Mirrors SDK AsyncFrameHandler.
   */
  private fun feedInputBuffers() {
    val codec = decoder ?: return
    while (true) {
      // stop() clears this before releasing the codec, which it does from another thread.
      if (decoderHandler == null) return
      val (index, frame) =
          synchronized(availableInputBuffers) {
            if (availableInputBuffers.isEmpty()) {
              null
            } else {
              incomingDataQueue.poll()?.let { availableInputBuffers.removeFirst() to it }
            }
          } ?: return
      submit(codec, index, frame)
    }
  }

  // Each queued buffer contains one complete access unit or configuration only.
  private fun submit(codec: MediaCodec, index: Int, frame: DecoderFrame) {
    var bufferQueued = false
    try {
      val inputBuffer = codec.getInputBuffer(index)

      if (inputBuffer == null || !active) {
        codec.queueInputBuffer(index, 0, 0, 0, 0)
        bufferQueued = true
        return
      }

      frame.data.rewind()
      inputBuffer.clear()
      inputBuffer.put(frame.data)
      inputBuffer.flip()
      val clampedSize = minOf(frame.size, inputBuffer.limit() - frame.offset)
      codec.queueInputBuffer(
          index,
          frame.offset,
          clampedSize,
          frame.presentationTimeUs,
          frame.flags,
      )
      bufferQueued = true
    } catch (e: Throwable) {
      Log.e(TAG, "Input buffer error: ${e.message}", e)
      if (active) active = false
    } finally {
      if (!bufferQueued) {
        try {
          codec.queueInputBuffer(index, 0, 0, 0, 0)
        } catch (_: Throwable) {}
      }
    }
  }

  private fun onOutputBuffer(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
    if (codec !== decoder || decoderHandler == null) return // revoked buffers belong to queued release
    try {
      if (!active || info.size == 0) {
        codec.releaseOutputBuffer(index, false)
        return
      }
      // Render directly to the Surface — the GPU handles YUV→RGB conversion.
      codec.releaseOutputBuffer(index, true)
      safety.delivery.StreamPerformanceProbe.output()
    } catch (e: Throwable) {
      Log.e(TAG, "Output buffer error: ${e.message}", e)
      try {
        codec.releaseOutputBuffer(index, false)
      } catch (_: Throwable) {}
    }
  }

}
