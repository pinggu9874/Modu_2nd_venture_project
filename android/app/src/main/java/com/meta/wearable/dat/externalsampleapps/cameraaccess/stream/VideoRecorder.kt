/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This source code is licensed under the license found in the
 * LICENSE file in the root directory of this source tree.
 */

package com.meta.wearable.dat.externalsampleapps.cameraaccess.stream

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** API compatibility only. No recorder, audio route, callback, file, or URI grant is created. */
sealed interface RecordingResult {
  data class Completed(val uri: Uri) : RecordingResult
  data object NoRecording : RecordingResult
  data object Failed : RecordingResult
}

/**
 * Deliberately quarantined sample recorder in the v040 state-verification APK.
 * Do not restore the upstream implementation until the media preservation pipeline is approved.
 * Existing cache files are neither enumerated nor changed, including on failure and close.
 */
@Suppress("UNUSED_PARAMETER")
class VideoRecorder(context: Context, scope: CoroutineScope) {
  val isRecording: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
  val recordingElapsedSeconds: StateFlow<Long> = MutableStateFlow(0L).asStateFlow()
  val hasStartedWriting: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
  val audioActive: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()

  fun setAudioInputHandler(handler: AudioInputHandler) = Unit
  fun setIncludeAudio(include: Boolean) = Unit
  suspend fun prewarmGlassesAudio() = Unit
  suspend fun releaseGlassesAudioPrewarm() = Unit
  fun writeCompressedFrame(data: ByteArray, presentationTimeUs: Long, width: Int,
                           height: Int, isCodecConfig: Boolean = false) = Unit
  suspend fun startRecording(codecConfig: ByteArray? = null): Boolean = false
  suspend fun stopRecording(): RecordingResult = RecordingResult.NoRecording
  fun close() = Unit
}
