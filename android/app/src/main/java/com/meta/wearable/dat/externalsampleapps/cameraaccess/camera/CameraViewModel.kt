/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This source code is licensed under the license found in the
 * LICENSE file in the root directory of this source tree.
 */

// CameraViewModel - DAT camera lifecycle, capture, and recording
//
// Drives the camera screen by exercising the SDK's camera lifecycle as explicit steps: create and
// start a DeviceSession, add and start a Stream, capture a photo or record video, stop the stream,
// end the session. Owns the screen-scoped pieces — the DeviceSession, its Stream, the on-device
// HEVC preview decoder, and the passthrough video recorder. The UI binds to the SDK's own
// DeviceSessionState / StreamState so the sample shows the real state machine.

package com.meta.wearable.dat.externalsampleapps.cameraaccess.camera

import android.app.Application
import android.util.Log
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.Stream
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.camera.types.VideoFrame
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.DeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.externalsampleapps.cameraaccess.R
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.AudioInputHandler
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.HevcDecoder
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.HevcParameterSetCollector
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.StreamingService
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.VideoRecorder
import com.meta.wearable.dat.externalsampleapps.cameraaccess.wearables.WearablesViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CameraViewModel(
    application: Application,
    private val wearablesViewModel: WearablesViewModel,
) : AndroidViewModel(application) {

  // Debug harness hooks: observe the real callback worker; never inject SDK events.
  internal suspend fun safetyRecordsForTest(): List<String> = safetyDiagnostics.recordsForTest()
  internal suspend fun awaitSafetyDiagnosticsClosedForTest() = safetyDiagnostics.awaitClosed()
  internal fun disableSafetyAudioForTest() { _uiState.update { it.copy(includeAudioInStream = false) } }

  companion object {
    private const val TAG = "CameraAccess:CameraViewModel"
    private const val FRAME_RATE = 24
    private const val KEYFRAME_WAIT_STEP_MS = 25L
    private const val KEYFRAME_WAIT_MAX_MS = 500L
  }

  private class RecorderFrame(
      val data: ByteArray,
      val presentationTimeUs: Long,
      val width: Int,
      val height: Int,
      val isCodecConfig: Boolean,
  )

  private val safetyDiagnostics = safety.capture.AndroidCallbackDiagnostics(application, onStop = { terminateSafetySession("journal_failure") }, onPolicyStop = { pauseForPolicy81() }) {
    wearablesViewModel.setRecentError(it)
  }
  @Volatile private var safetyTicket: java.util.UUID? = null
  private val safetyLifecycle = safety.capture.SessionLifecycle()
  private var safetyLease: safety.capture.SessionLifecycle.Lease? = null
  private var safetyDevice: String? = null
  private var safetyEndingJob: Job? = null
  private var safetyStreamEnding = false
  private val safetyCleanupMutex = Mutex()

  private fun acceptsSafetyAttempt(attempt: java.util.UUID?): Boolean =
      attempt != null && attempt == safetyTicket && safetyLifecycle.accepts(safetyLease)

  // Stop admission synchronously; SDK stop can emit reentrant callbacks.
  private fun terminateSafetySession(reason: String) {
    transientPreview.cancel()
    safety.delivery.StopTrace81.note("app_session_teardown",reason)
if(reason=="device_changed") safety.delivery.LinkHint82.checkOwnProcess { if(!_uiState.value.isStreaming) wearablesViewModel.setRecentError("안경 재연결 필요 · 링크 전환 시간 초과 1058. Meta AI에서 연결을 확인한 뒤 세션을 다시 시작하세요.") }
    val lease = safetyLease
    if (!synchronized(decoderLock) { safetyLifecycle.requestEnd(lease) }) return
    val current = session
    safetyTicket = null
    synchronized(decoderLock) { safety.delivery.AndroidDeliveryHub.mediaEnd() }
    safetyDiagnostics.cancel()
    sessionStateJob?.cancel()
    sessionErrorJob?.cancel()
    videoJob?.cancel()
    streamStateJob?.cancel()
    streamErrorJob?.cancel()
    _uiState.update { it.copy(sessionState = DeviceSessionState.STOPPING,
        streamState = StreamState.STOPPING, hasReceivedFirstFrame = false,
        isStartingStream = false, isCapturingPhoto = false, showCameraPermissionRedirectConfirm = false) }
    var stopRequested = true
    try { current?.stop() } catch (_: Exception) { stopRequested = false }
    safetyEndingJob = viewModelScope.launch {
      // Bounded wait is only for confirmation. It never turns an SDK timeout into success.
      val sdkConfirmed = stopRequested && (current == null ||
          withTimeoutOrNull(3000) { current.state.first { it == DeviceSessionState.STOPPED }; true } == true)
      safety.delivery.StopTrace81.note("sdk_end_confirmation", "reason=$reason confirmed=$sdkConfirmed state=${current?.state?.value?.name}")
      var cleaned = false
      try {
        val finalized = withTimeoutOrNull(5000) {
          safetyCleanupMutex.withLock {
            try {
              if (videoRecorder.isRecording.value) stopVideoRecording()
              videoRecorder.releaseGlassesAudioPrewarm()
              true
            } finally {
              clearStreamResources()
            }
          }
        } == true
        cleaned = finalized
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        // Shared resources may still be in use. Keep admission locked until ViewModel disposal.
      } finally {
        cleanupSession()
        if (!sdkConfirmed) session = current // retain for best-effort disposal retry
        safetyLifecycle.finish(lease, cleaned && sdkConfirmed)
        _uiState.update { it.copy(sessionState = if (cleaned && sdkConfirmed)
            DeviceSessionState.STOPPED else DeviceSessionState.STOPPING,
            isStartingStream = false, showCameraPermissionRedirectConfirm = false) }
        if (!cleaned || !sdkConfirmed) {
          wearablesViewModel.setRecentError("연결 종료를 확인하지 못했습니다. 수집을 차단했습니다. 화면을 닫고 기기 연결을 확인해 주세요.")
        } else if (reason != "user" && reason != "sdk_stopped") {
          wearablesViewModel.setRecentError("안경 재연결 필요 · Meta AI에서 연결 상태를 확인한 뒤 세션을 다시 시작하세요.")
        }
      }
    }
  }

  private val deviceSelector: DeviceSelector = wearablesViewModel.deviceSelector

  private val _uiState = MutableStateFlow(CameraUiState())
  val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

  private var session: DeviceSession? = null
  private var camera: Camera? = null
  private var stream: Stream? = null

  // Recording pieces. The single compressed-HEVC stream feeds both the on-screen decoder and the
  // passthrough MP4 writer.
  private val audioInputHandler = AudioInputHandler(application)
  private val videoRecorder = VideoRecorder(application, viewModelScope)

  // Preview decode runs off the main thread; single-threaded so frames stay in order.
  private val frameDispatcher = Dispatchers.Default.limitedParallelism(1)

  // Recording muxes on a serialized dispatcher fed by an unbounded channel, so it never stalls the
  // live preview and keeps frames in order.
  private val recorderDispatcher = Dispatchers.Default.limitedParallelism(1)
  private val recorderChannel = Channel<RecorderFrame>(Channel.UNLIMITED)

  // Guards decoder create/teardown so a frame can't bind a new decoder to a Surface that
  // setSurface(null) just released — the @Volatile refs alone can't fix that check-then-act.
  private val decoderLock = Any()

  // @Volatile: single refs shared by the frame-collector and main threads, nulled at teardown.
  @Volatile private var hevcDecoder: HevcDecoder? = null
  @Volatile private var decoderSurface: Surface? = null

  // Accumulates the stream's HEVC parameter sets (VPS/SPS/PPS) so a recording (or decoder) started
  // mid-stream can be primed with a complete format. The SDK emits the VPS once at stream start, so
  // a partial set yields an unfinalizable file ("Missing codec specific data"). Internally
  // synchronized.
  private val csdCollector = HevcParameterSetCollector()

  private var sessionStateJob: Job? = null
  private var sessionErrorJob: Job? = null
  private var videoJob: Job? = null
  private var streamStateJob: Job? = null
  private var streamErrorJob: Job? = null

  init {
    videoRecorder.setAudioInputHandler(audioInputHandler)

    // Drain recording frames off the preview thread.
    viewModelScope.launch(recorderDispatcher) {
      for (frame in recorderChannel) {
        videoRecorder.writeCompressedFrame(
            frame.data,
            frame.presentationTimeUs,
            frame.width,
            frame.height,
            frame.isCodecConfig,
        )
      }
    }

    // Mirror the recorder's intent/elapsed into UI state.
    viewModelScope.launch {
      videoRecorder.isRecording.collect { recording ->
        _uiState.update { it.copy(isRecording = recording) }
      }
    }
    viewModelScope.launch {
      videoRecorder.recordingElapsedSeconds.collect { seconds ->
        _uiState.update { it.copy(recordingElapsedSeconds = seconds) }
      }
    }
    viewModelScope.launch {
      videoRecorder.audioActive.collect { active ->
        if (!active && videoRecorder.isRecording.value && _uiState.value.includeAudioInStream) {
          _uiState.update { it.copy(includeAudioInStream = false) }
        }
      }
    }

    // Observe identity, not merely hasActiveDevice: A -> B must end A's session.
    viewModelScope.launch {
      deviceSelector.activeDeviceFlow().collect { device ->
        safetyDevice = device?.identifier
        if (safetyLifecycle.lostDevice(safetyDevice) != null) terminateSafetySession("device_changed")
      }
    }

    // Keyed on the same predicate the scaffold navigates on, so a cancelled unregistration — which
    // reverts to REGISTERED — leaves an in-flight session untouched.
    viewModelScope.launch {
      wearablesViewModel.uiState
          .map { it.isRegistered }
          .distinctUntilChanged()
          .collect { isRegistered -> if (!isRegistered) handleUnregistered() }
    }
  }

  // MARK: - Surface

  fun setSurface(surface: Surface?) {
    synchronized(decoderLock) {
      decoderSurface = surface
      if (surface == null) {
        hevcDecoder?.stop()
        hevcDecoder = null
      }
    }
  }

  // MARK: - Lifecycle step 1: session

  /** Creates and starts a [DeviceSession] (no stream yet). */
  fun startSession() {
    safety.delivery.StreamPerformanceProbe.begin()
    safety.delivery.DatDiagnostics.snapshot(getApplication(), "before_session_start")
    if (!safety.delivery.AndroidDeliveryHub.canCollect()) { wearablesViewModel.setRecentError("행사 상태를 확인한 뒤 다시 시작해 주세요."); return }
    if (_uiState.value.hasSession) return
    val lease = safetyLifecycle.begin(wearablesViewModel.uiState.value.isRegistered,
        deviceSelector.activeDevice()?.identifier) ?: return
    safetyLease = lease
    if (!safety.delivery.GlassesGate.ready()) { wearablesViewModel.setRecentError(safety.delivery.GlassesGate.recovery); return }
    Wearables.createSession(deviceSelector)
        .onSuccess { created ->
          if (!safetyLifecycle.accepts(lease)) { created.stop(); return@onSuccess }
          session = created
          // Subscribe before start() so no initial transitions are missed.
          observeSession(created, lease)
          _uiState.update { it.copy(sessionState = DeviceSessionState.STARTING) }
          try { created.start() } catch (_: Exception) { terminateSafetySession("start_failed") }
        }
        .onFailure { error, _ ->
          Log.e(TAG, "Failed to start session: ${error.description}")
          wearablesViewModel.setRecentError(error.getLocalizedDescription(getApplication()))
          safetyLifecycle.requestEnd(lease)
          safetyLifecycle.finish(lease, true)
          cleanupSession()
        }
  }

  /**
   * Ends the device session. The stream and any in-progress recording are not torn down here
   * directly — stopping the session drives the SDK's stream to a terminal state, which the
   * stream-state collector observes (see [onStreamTerminated]) to stop recording and release stream
   * resources.
   */
  fun endSession() {
    terminateSafetySession("user")
  }

  private fun observeSession(session: DeviceSession, lease: safety.capture.SessionLifecycle.Lease) {
    sessionStateJob = viewModelScope.launch {
      session.state.collect { state ->
        safety.delivery.StopTrace81.note("sdk_session_state",state.name)
        safety.delivery.DatDiagnostics.snapshot(getApplication(), "session_" + state.name)
        if (!safetyLifecycle.accepts(lease) || this@CameraViewModel.session !== session) return@collect
        _uiState.update { it.copy(sessionState = state) }
        if (state == DeviceSessionState.STOPPED) {
          terminateSafetySession("sdk_stopped")
        }
      }
    }
    sessionErrorJob = viewModelScope.launch {
      session.errors.collect { error ->
        safety.delivery.StopTrace81.note("sdk_session_error",safety.delivery.StopTrace81.code(error))
        safety.delivery.DatDiagnostics.snapshot(getApplication(), "session_error")
        if (!safetyLifecycle.accepts(lease) || this@CameraViewModel.session !== session) return@collect
        // All session errors surface through the snackbar, including
        // DAT_APP_ON_THE_GLASSES_UPDATE_REQUIRED, which the SDK delivers as a one-shot event.
        transientPreview.cancel()
        Log.e(TAG, "Session error: ${error.description}")
        wearablesViewModel.setRecentError(safety.delivery.LinkHint82.describe(error.description, error.getLocalizedDescription(getApplication())))
      }
    }
  }

  private fun cleanupSession() {
    safetyTicket = null
    synchronized(decoderLock) { safety.delivery.AndroidDeliveryHub.mediaEnd() }
    safetyDiagnostics.cancel()
    sessionStateJob?.cancel()
    sessionStateJob = null
    sessionErrorJob?.cancel()
    sessionErrorJob = null
    session = null
  }

  // MARK: - Lifecycle step 2: stream (preview)

  /**
   * Starts the camera stream (preview). Requires an active session. Camera permission is checked
   * first (a query, no redirect); if it isn't granted, the actual request — which redirects to the
   * Meta AI app — is deferred to [confirmCameraPermissionRedirect] so the app-switch is confirmed.
   */
  fun startStreaming() {
    transientPreview.cancel()
    safety.delivery.StopTrace81.note("app_preview_start")
    if (!_uiState.value.isSessionActive) {
      wearablesViewModel.setRecentError(
          getApplication<Application>().getString(R.string.error_start_session_first),
      )
      return
    }
    if (stream != null || _uiState.value.isStartingStream || safetyStreamEnding ||
        !safetyLifecycle.accepts(safetyLease)) return
    if (!safety.delivery.AndroidDeliveryHub.canCollect()) { wearablesViewModel.setRecentError("행사 상태를 확인한 뒤 다시 시작해 주세요."); return }
    _uiState.update { it.copy(isStartingStream = true) }
    viewModelScope.launch {
      val lease = safetyLease
      val safetyAttempt = try { safetyDiagnostics.beginCommitted() } catch (_: Exception) {
        _uiState.update { it.copy(isStartingStream = false) }
        return@launch
      }
      if (!safetyLifecycle.accepts(lease) || !safety.delivery.AndroidDeliveryHub.canCollect()) {
        safetyDiagnostics.cancel()
        _uiState.update { it.copy(isStartingStream = false) }
        return@launch
      }
      safetyTicket = safetyAttempt
      try {
        resolvePreviewPermissions(safetyAttempt, requestMissing = null)
      } finally {
        if (acceptsSafetyAttempt(safetyAttempt)) _uiState.update { it.copy(isStartingStream = false) }
      }
    }
  }

  /** Confirmed from the permission prompt: requests camera access, then starts the stream. */
  fun confirmCameraPermissionRedirect(
      requestPermission: suspend (Permission) -> PermissionStatus,
  ) {
    _uiState.update { it.copy(showCameraPermissionRedirectConfirm = false) }
    if (!_uiState.value.isSessionActive || stream != null) return
    val safetyAttempt = safetyTicket
    if (!acceptsSafetyAttempt(safetyAttempt)) return
    viewModelScope.launch {
      resolvePreviewPermissions(safetyAttempt, requestMissing = requestPermission)
    }
  }

  private suspend fun resolvePreviewPermissions(
      attempt: java.util.UUID?,
      requestMissing: (suspend (Permission) -> PermissionStatus)?,
  ) {
    val withAudio = safety.delivery.FieldRuntime.audioEnabled()
    val required = if (withAudio) listOf(Permission.CAMERA, Permission.MICROPHONE) else listOf(Permission.CAMERA)
    try {
      for (permission in required) {
        if (!acceptsSafetyAttempt(attempt)) return
        var status: PermissionStatus? = null
        Wearables.checkPermissionStatus(permission)
            .onSuccess { status = it }
            .onFailure { error, _ ->
              Log.w(TAG, "Permission lookup failed: $permission")
              if (acceptsSafetyAttempt(attempt)) wearablesViewModel.setRecentError(error.getLocalizedDescription(getApplication()))
            }
        if (!acceptsSafetyAttempt(attempt)) return
        val checked = status ?: return
        Log.i("SafetyPermission", "check $permission granted=" + (checked == PermissionStatus.Granted))
        if (permission == Permission.CAMERA) safetyDiagnostics.permission(attempt, checked)
        if (checked == PermissionStatus.Granted) continue
        if (requestMissing == null) {
          _uiState.update { it.copy(showCameraPermissionRedirectConfirm = true) }
          return
        }
        val result = requestMissing(permission)
        if (!acceptsSafetyAttempt(attempt)) return
        Log.i("SafetyPermission", "request $permission granted=" + (result == PermissionStatus.Granted))
        if (permission == Permission.CAMERA) safetyDiagnostics.permission(attempt, result)
        if (result != PermissionStatus.Granted) {
          val label = if (permission == Permission.CAMERA) "카메라" else "마이크"
          wearablesViewModel.setRecentError("Meta AI에서 안경의 " + label + " 권한을 확인해 주세요.")
          return
        }
      }
      if (acceptsSafetyAttempt(attempt) && _uiState.value.isSessionActive && stream == null) {
        beginStream(attempt, withAudio)
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (error: Exception) {
      Log.w("SafetyPermission", "Permission flow failed: " + error.javaClass.simpleName)
      if (acceptsSafetyAttempt(attempt)) wearablesViewModel.setRecentError("안경 권한을 확인하지 못했습니다. Meta AI 연결 상태를 확인해 주세요.")
    }
  }

  fun cancelCameraPermissionRedirect() {
    safetyTicket = null
    synchronized(decoderLock) { safety.delivery.AndroidDeliveryHub.mediaEnd() }
    safetyDiagnostics.cancel()
    _uiState.update { it.copy(showCameraPermissionRedirectConfirm = false) }
  }

  private fun beginStream(safetyAttempt: java.util.UUID?, withAudio: Boolean) {
    if (!safety.delivery.AndroidDeliveryHub.canCollect()) { endSession(); return }
    if (!acceptsSafetyAttempt(safetyAttempt) || !_uiState.value.isSessionActive) return
    val current = session ?: return
    if (stream != null) return
    // Foreground service keeps the stream/recording alive while backgrounded.
    StreamingService.start(getApplication())
    current
        .addCamera(
            StreamConfiguration(
                audioCodec = if(withAudio) com.meta.wearable.dat.camera.types.AudioCodec.PCM(com.meta.wearable.dat.camera.types.AudioSampleRate.RATE_16000,1) else null,
                videoQuality = safety.delivery.VideoDiagnostics82.quality(getApplication()),
                frameRate = safety.delivery.VideoDiagnostics82.fps(getApplication()),
                // Compressed HEVC so frames feed both the on-screen decoder and the passthrough
                // MP4 writer.
                compressVideo = true,
            ),
        )
        .onSuccess { addedCamera ->
          if (!acceptsSafetyAttempt(safetyAttempt) || session !== current) {
            addedCamera.close()
            return@onSuccess
          }
          camera = addedCamera
          val added = addedCamera.stream
          stream = added
          // Subscribe before start() so no initial transitions are missed.
          setupStreamListeners(added, safetyAttempt, withAudio)
          _uiState.update { it.copy(streamState = StreamState.STARTING) }
          added.start().onFailure { error, _ ->
            if (!acceptsSafetyAttempt(safetyAttempt)) return@onFailure
            safetyDiagnostics.fail(safetyAttempt)
            Log.e(TAG, "Failed to start stream: ${error.description}")
            wearablesViewModel.setRecentError(error.getLocalizedDescription(getApplication()))
            // A failed start leaves the stream attached and the FGS running — tear both down so the
            // UI doesn't stick at STARTING, matching the addCamera() failure path below.
            clearStreamResources()
          }
        }
        .onFailure { error, _ ->
          if (!acceptsSafetyAttempt(safetyAttempt)) return@onFailure
          safetyDiagnostics.fail(safetyAttempt)
          Log.e(TAG, "Failed to add camera: ${error.description}")
          StreamingService.stop(getApplication())
          wearablesViewModel.setRecentError(error.getLocalizedDescription(getApplication()))
        }
  }

  /** Stops the camera stream but keeps the [DeviceSession] connected. */
  private val transientPreview = safety.delivery.PreviewHold81()

  private fun previewScope81(): safety.delivery.PreviewHold81.Scope? {
    val owner = safety.delivery.AndroidDeliveryHub.current() ?: return null
    val currentSession = session ?: return null
    val network = getApplication<Application>().getSystemService(android.net.ConnectivityManager::class.java).activeNetwork ?: return null
    return safety.delivery.PreviewHold81.Scope(currentSession, owner, network,
        safety.delivery.FieldRuntime.captureGeneration.get(), safety.delivery.FieldRuntime.previewFence81.get(), owner.previewFence81.get())
  }

  fun pauseForPolicy81() {
    val owner = safety.delivery.AndroidDeliveryHub.current()
    val temporary = owner?.canWaitForControl81() == true && safety.delivery.FieldRuntime.canWaitForFeed81()
    val pending = transientPreview.pending
    if ((pending || _uiState.value.isStreaming) &&
        transientPreview.hold(previewScope81(), android.os.SystemClock.elapsedRealtime(), temporary)) {
      if (!pending) {
        safety.delivery.StopTrace81.note("hold_stop_preview", safety.delivery.FieldRuntime.traceGate81())
        stopPreviewTransport81()
      }
      return
    }
    terminateSafetySession("policy_denied_or_hold_expired")
  }

  /** Never registers an app, creates a device session, or starts while authorization is stale. */
  fun pollPolicyHold81(focused: Boolean): Boolean {
    if (!transientPreview.pending) return false
    val owner = safety.delivery.AndroidDeliveryHub.current()
    val now = android.os.SystemClock.elapsedRealtime()
    val scope = previewScope81()
    if (!transientPreview.valid(scope, now) || owner?.canWaitForControl81() != true ||
        !safety.delivery.FieldRuntime.canWaitForFeed81()) {
      terminateSafetySession("policy_hold_expired")
      return true
    }
    val state = _uiState.value
    val ready = focused && state.isSessionActive && !state.isStartingStream &&
        !state.showCameraPermissionRedirectConfirm && !safetyStreamEnding && stream == null &&
        owner.canContact() && owner.canCollect() && owner.videoArmed() && safety.delivery.FieldRuntime.allowed()
    if (transientPreview.take(scope, now, ready)) {
      safety.delivery.StopTrace81.note("fresh_grants_resume_preview", safety.delivery.FieldRuntime.traceGate81())
      startStreaming()
    }
    return true
  }


  fun stopStreaming() {
    transientPreview.cancel()
    stopPreviewTransport81()
  }

  private fun stopPreviewTransport81() {
    safety.delivery.StopTrace81.note("app_preview_stop_entry")
    safetyTicket = null
    synchronized(decoderLock) { safety.delivery.AndroidDeliveryHub.mediaEnd() }
    safetyDiagnostics.cancel()
    _uiState.update { it.copy(isStartingStream = false, showCameraPermissionRedirectConfirm = false) }
    val current = camera ?: return
    _uiState.update { it.copy(streamState = StreamState.STOPPING) }
    current.stop()
    // The stream-state collector converges teardown when STOPPED/CLOSED arrives.
  }

  private var safetyAudioJob: kotlinx.coroutines.Job? = null
  private fun setupStreamListeners(stream: Stream, safetyAttempt: java.util.UUID?, withAudio: Boolean) {
    if(withAudio) safetyAudioJob=viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) { val probe=if(safety.delivery.AudioInbox.delayAfterWindow) safety.delivery.PcmArrival() else null; try { stream.audioStream.collect { probe?.record(it.buffer.remaining(),it.presentationTimeUs); safety.delivery.FieldRuntime.pcm(it.buffer,it.presentationTimeUs) } } finally { probe?.close() } }
    val lease = safetyLease
    videoJob =
        viewModelScope.launch(frameDispatcher) {
          stream.videoStream.collect {
            synchronized(decoderLock) {
              if (this@CameraViewModel.stream === stream && acceptsSafetyAttempt(safetyAttempt)) handleVideoFrame(it)
            }
          }
        }
    streamStateJob = viewModelScope.launch {
      // state replays its current value (STOPPED) on subscribe, and we subscribe before start().
      var hasBeenActive = false
      stream.state.collect { state ->
        safety.delivery.StopTrace81.note("sdk_stream_state",state.name)
        if (this@CameraViewModel.stream !== stream || !safetyLifecycle.accepts(lease)) return@collect
        if (state == StreamState.STREAMING) transientPreview.streaming(previewScope81())
        safetyDiagnostics.stream(safetyAttempt, state)
        _uiState.update { it.copy(streamState = state) }
        val isTerminal = state == StreamState.STOPPED || state == StreamState.CLOSED
        if (!isTerminal) {
          if (!hasBeenActive && _uiState.value.includeAudioInStream) {
            viewModelScope.launch {
              try {
                safetyCleanupMutex.withLock {
                  if (safetyLifecycle.accepts(lease) && this@CameraViewModel.stream === stream)
                    videoRecorder.prewarmGlassesAudio()
                }
              } catch (e: CancellationException) {
                throw e
              } catch (e: Exception) {
                Log.e(TAG, "stream-active glasses audio prewarm failed", e)
              }
            }
          }
          hasBeenActive = true
        } else if (hasBeenActive) {
          hasBeenActive = false
          onStreamTerminated()
        }
      }
    }
    streamErrorJob = viewModelScope.launch {
      stream.errorStream.collect { error ->
        safety.delivery.StopTrace81.note("sdk_stream_error",safety.delivery.StopTrace81.code(error))
        if (this@CameraViewModel.stream !== stream || !safetyLifecycle.accepts(lease)) return@collect
        safetyDiagnostics.fail(safetyAttempt)
        transientPreview.cancel()
        Log.e(TAG, "Stream error: ${error.description}")
        wearablesViewModel.setRecentError(safety.delivery.LinkHint82.describe(error.description, error.getLocalizedDescription(getApplication())))
      }
    }
  }

  private fun handleVideoFrame(videoFrame: VideoFrame) {
    if (!videoFrame.isCodecConfig) { safety.delivery.VideoDiagnostics82.frame(videoFrame.width,videoFrame.height,videoFrame.buffer.remaining()); safety.delivery.StreamPerformanceProbe.receive(videoFrame.presentationTimeUs,videoFrame.width,videoFrame.height) }
    if (!safety.delivery.FieldRuntime.allowed() && !safety.delivery.FieldRuntime.offline("video")) return
    if (!videoFrame.isCompressed) return

    val buffer = videoFrame.buffer
    val width = videoFrame.width
    val height = videoFrame.height
    val presentationTimeUs = videoFrame.presentationTimeUs

    val byteArray = ByteArray(buffer.remaining())
    val originalPosition = buffer.position()
    buffer.get(byteArray)
    buffer.position(originalPosition)
    safety.delivery.AndroidDeliveryHub.mediaFrame(safetyTicket,byteArray,presentationTimeUs,width,height,videoFrame.isCodecConfig)

    // Accumulate the parameter sets so a recording (or decoder) started after stream start can be
    // primed with a complete VPS+SPS+PPS set.
    csdCollector.offer(byteArray)

    // Feed the preview decoder first so recorder muxing never delays it.
    // Lazily create the decoder once a Surface is available; it renders directly to it. Prime it
    // with the cached config in case the surface arrived after the config frame. Guarded so a
    // concurrent setSurface(null) can't leave a decoder bound to a released Surface.
    synchronized(decoderLock) {
      val surface = decoderSurface
      if (hevcDecoder == null && surface != null) {
        hevcDecoder =
            HevcDecoder().also { decoder ->
              decoder.start(width, height, surface)
              csdCollector.complete()?.let { decoder.decodeFrame(it, 0) }
            }
      }
      // Feed under the lock so teardown can't null the decoder between check and feed.
      hevcDecoder?.decodeFrame(byteArray, presentationTimeUs)
    }

    // Hand off to the recorder thread; never blocks the preview.
    if (videoRecorder.isRecording.value) {
      recorderChannel.trySend(
          RecorderFrame(byteArray, presentationTimeUs, width, height, videoFrame.isCodecConfig),
      )
    }

    if (!videoFrame.isCodecConfig && !_uiState.value.hasReceivedFirstFrame) {
      _uiState.update { it.copy(hasReceivedFirstFrame = true) }
    }
  }

  private fun onStreamTerminated() {
    if (safetyStreamEnding) return
    safetyStreamEnding = true
    val endingStream = stream
    val lease = safetyLease
    // Finalize an in-progress recording before releasing the foreground service / wake lock, so the
    // MP4 mux on Dispatchers.IO isn't cut off when the stream stops while backgrounded.
    viewModelScope.launch {
      try {
        val cleaned = withTimeoutOrNull(5000) {
          safetyCleanupMutex.withLock {
            if (safetyLifecycle.accepts(lease) && stream === endingStream) {
              if (videoRecorder.isRecording.value) stopVideoRecording()
              videoRecorder.releaseGlassesAudioPrewarm()
              if (safetyLifecycle.accepts(lease) && stream === endingStream) clearStreamResources()
            }
            true
          }
        } == true
        if (!cleaned) terminateSafetySession("stream_cleanup_timeout")
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        terminateSafetySession("stream_cleanup_failed")
      } finally {
        safetyStreamEnding = false
      }
    }
  }

  private fun clearStreamResources() {
    safety.delivery.StopTrace81.note("decoder_cleanup")
    safetyAudioJob?.cancel(); safetyAudioJob=null
    safetyTicket = null
    synchronized(decoderLock) { safety.delivery.AndroidDeliveryHub.mediaEnd() }
    safetyDiagnostics.cancel()
    videoJob?.cancel()
    videoJob = null
    streamStateJob?.cancel()
    streamStateJob = null
    streamErrorJob?.cancel()
    streamErrorJob = null
    synchronized(decoderLock) {
      hevcDecoder?.stop()
      hevcDecoder = null
    }
    csdCollector.reset()
    StreamingService.stop(getApplication())
    // STOPPED is restartable, so only stop() detaches the capability; without it the next
    // addCamera() fails with "a capability of this type is already active". Stopping the camera
    // cascades to its stream child.
    stopCamera(camera)
    camera = null
    stream = null
    _uiState.update { it.copy(streamState = StreamState.STOPPED, hasReceivedFirstFrame = false) }
  }

  /**
   * Stops the camera by closing it. Accepting a [java.io.Closeable] parameter satisfies the
   * AutoCloseableUse detector, which skips methods that take an AutoCloseable argument — the camera
   * outlives any single `use {}` block, so it is stopped explicitly here rather than auto-closed.
   */
  private fun stopCamera(capability: java.io.Closeable?) {
    capability?.close()
  }

  // MARK: - Capture

  fun capturePhoto() {
    blockRawMedia()
  }

  // MARK: - Recording

  @Suppress("UNUSED_PARAMETER")
  fun toggleRecording(requestRecordAudioPermission: suspend () -> Boolean) { blockRawMedia() }

  @Suppress("UNUSED_PARAMETER")
  fun startVideoRecording(requestRecordAudioPermission: suspend () -> Boolean) { blockRawMedia() }

  suspend fun stopVideoRecording() {
    videoRecorder.stopRecording()
    blockRawMedia()
  }

  fun toggleMic() { blockRawMedia() }

  private fun blockRawMedia() {
    _uiState.update { it.copy(isCapturingPhoto = false, isRecording = false,
        recordingElapsedSeconds = 0L, includeAudioInStream = false) }
    wearablesViewModel.setRecentError(safety.media.RawMediaBoundary.MESSAGE)
  }

  // MARK: - Dismissers

  fun dismissCapturePreview() {
    // Forget only this display reference. Never delete or export an existing file.
    _uiState.update { it.copy(activePreview = null) }
  }

  internal fun safetySeedMediaForTest(preview: CapturePreview) {
    check(com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig.DEBUG)
    _uiState.update { it.copy(activePreview = preview, isCapturingPhoto = true,
        isRecording = true, includeAudioInStream = true) }
  }

  // MARK: - Unregistration

  /**
   * Ends the session once the app is no longer registered. Unregistering does not stop a live
   * [DeviceSession] — the SDK leaves that to the app — and this view model is scoped to the
   * activity rather than the camera screen, so nothing else would tear the session down before the
   * next registration brought the screen back mid-stream.
   *
   * Stopping is enough on its own: it closes the attached capabilities, and the resulting terminal
   * session and stream states drive the existing collectors through [onStreamTerminated] and
   * [cleanupSession].
   */
  private fun handleUnregistered() {
    terminateSafetySession("unregistered")
  }

  override fun onCleared() {
    val safetyEndSession=session; val safetyEndStream=stream
    safety.delivery.StreamPerformanceProbe.awaitClosed({safetyEndSession?.state?.value?.name ?: "absent"},{safetyEndStream?.state?.value?.name ?: "absent"})
    super.onCleared()
    safetyLifecycle.dispose()
    safetyTicket = null
    synchronized(decoderLock) { safety.delivery.AndroidDeliveryHub.mediaEnd() }
    safetyEndingJob?.cancel()
    // One SDK/decoder failure must not skip the remaining disposal steps.
    runCatching { clearStreamResources() }
    runCatching { session?.stop() }
    cleanupSession()
    runCatching { audioInputHandler.cleanup() }
    runCatching { videoRecorder.close() }
    recorderChannel.close()
    safetyDiagnostics.close()
  }

  class Factory(
      private val application: Application,
      private val wearablesViewModel: WearablesViewModel,
  ) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      if (modelClass.isAssignableFrom(CameraViewModel::class.java)) {
        @Suppress("UNCHECKED_CAST")
        return CameraViewModel(application, wearablesViewModel) as T
      }
      throw IllegalArgumentException("Unknown ViewModel class")
    }
  }
}
