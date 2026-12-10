package safety.delivery

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModelStore
import com.meta.wearable.dat.externalsampleapps.cameraaccess.camera.CameraViewModel
import com.meta.wearable.dat.externalsampleapps.cameraaccess.camera.CapturePreview
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.AudioInputHandler
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.RecordingResult
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.VideoRecorder
import com.meta.wearable.dat.externalsampleapps.cameraaccess.ui.shareCapture
import com.meta.wearable.dat.externalsampleapps.cameraaccess.wearables.WearablesViewModel
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** Emulator-only invocation is enforced by DeliveryCheckActivity. Synthetic files are retained. */
object MediaBoundaryChecks {
  fun run(context: Context, verify: (String, Boolean) -> Unit) = runBlocking {
    val application = context.applicationContext as Application
    val marker = UUID.randomUUID().toString()
    val recordings = File(context.cacheDir, "recordings").apply { mkdirs() }
    val images = File(context.cacheDir, "images").apply { mkdirs() }
    val fixture = File(recordings, "v040-existing-$marker.mp4")
    val partial = File(recordings, "v040-failed-$marker.mp4")
    val photo = File(images, "v040-existing-$marker.png")
    for ((index, file) in listOf(fixture, partial, photo).withIndex()) {
      check(file.createNewFile())
      file.writeBytes("synthetic-v040-preserve-$index-$marker".toByteArray())
    }
    fun tree() = listOf(recordings, images).flatMap { dir -> dir.walkTopDown().filter { it.isFile }.toList() }
      .associate { it.relativeTo(context.cacheDir).path to MessageDigest.getInstance("SHA-256").digest(it.readBytes()).toList() }
    val before = tree()
    val scope = CoroutineScope(SupervisorJob()+Dispatchers.Default)
    val recorder = VideoRecorder(context, scope)
    var pcmCalls = 0
    val audio = AudioInputHandler(context)
    audio.pcmDataCallback = { _, _, _ -> pcmCalls++; error("Quarantined callback invoked") }
    val callback = audio.pcmDataCallback
    try {
      recorder.setAudioInputHandler(audio)
      recorder.setIncludeAudio(true)
      recorder.prewarmGlassesAudio()
      verify("recorder start refuses raw media before allocating writer", !recorder.startRecording(byteArrayOf(1,2,3)) && !recorder.isRecording.value)
      recorder.writeCompressedFrame(byteArrayOf(1,2,3), 1L, 1, 1, true)
      recorder.writeCompressedFrame(byteArrayOf(), -1L, -1, -1)
      verify("late or malformed frames cannot arm writer or PCM callback", !recorder.hasStartedWriting.value && !recorder.audioActive.value && pcmCalls==0 && audio.pcmDataCallback===callback)
      verify("stop without an admitted recording cannot produce a URI", recorder.stopRecording()===RecordingResult.NoRecording)
      recorder.releaseGlassesAudioPrewarm()
      recorder.close(); recorder.close()
      verify("failure and repeated close preserve existing photo and video bytes", before==tree())
      verify("recorder start after close remains disabled", !recorder.startRecording() && recorder.stopRecording()===RecordingResult.NoRecording && recorder.recordingElapsedSeconds.value==0L)

      var launched = 0
      val guarded = object: ContextWrapper(context) {
        override fun startActivity(intent: Intent) { launched++; error("Sharing must not launch an activity") }
        override fun getCacheDir(): File = error("Sharing must not write cache files")
      }
      val staleVideo = CapturePreview.Video(Uri.fromFile(fixture))
      val stalePhoto = CapturePreview.Photo(Bitmap.createBitmap(1,1,Bitmap.Config.ARGB_8888))
      verify("direct video share is denied without external launch", !shareCapture(guarded,staleVideo) && launched==0)
      verify("direct photo share creates no cache or external launch", !shareCapture(guarded,stalePhoto) && launched==0 && before==tree())

      val store = ViewModelStore()
      var camera: CameraViewModel? = null
      try {
        withContext(Dispatchers.Main) {
          val wearables = WearablesViewModel(application)
          val vm = CameraViewModel(application,wearables)
          camera = vm
          store.put("wearables",wearables); store.put("camera",vm)
          var permissionCalls = 0
          vm.safetySeedMediaForTest(staleVideo)
          vm.capturePhoto()
          verify("capture entry rejects even stale active capture state", !vm.uiState.value.isCapturingPhoto && vm.uiState.value.activePreview===staleVideo)
          vm.startVideoRecording { permissionCalls++; error("Mic permission must not be requested") }
          vm.toggleRecording { permissionCalls++; error("Mic permission must not be requested") }
          vm.toggleMic()
          verify("record and mic entry points cannot invoke permission callback", permissionCalls==0 && !vm.uiState.value.isRecording && !vm.uiState.value.includeAudioInStream)
          vm.stopVideoRecording()
          verify("stop cannot publish a newly recorded preview", vm.uiState.value.activePreview===staleVideo)
          vm.dismissCapturePreview()
          verify("dismiss forgets only preview and retains original file", vm.uiState.value.activePreview==null && before==tree())
          vm.safetySeedMediaForTest(CapturePreview.Video(Uri.fromFile(partial)))
          vm.endSession()
          vm.stopStreaming()
        }
      } finally {
        withContext(Dispatchers.Main) { store.clear() }
        camera?.awaitSafetyDiagnosticsClosedForTest()
      }
      verify("ViewModel failure cleanup preserves complete and partial media files", before==tree())
      verify("all preexisting synthetic files and other media remain byte-identical", before==tree() && listOf(fixture,partial,photo).all { it.isFile })
    } finally {
      recorder.close()
      audio.pcmDataCallback = null
      audio.cleanup()
      scope.cancel()
    }
  }
}
