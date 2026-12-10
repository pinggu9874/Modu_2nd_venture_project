package safety.delivery

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PersistableBundle
import android.os.PowerManager
import android.os.SystemClock
import safety.sender.SourceBinding
import java.util.concurrent.Executors

private const val SCOPE = "saved_video_scope"
private const val JOB_ID = 1180901
private const val WINDOW_MS = 120_000L
private fun SourceBinding.scopeKey() = "$eventId/$sourceId"

/** Owns the brief, visible transfer of already committed bytes. The existing relay remains the only sender. */
class SavedVideoTransfer : Service() {
    companion object {
        private const val CHANNEL = "saved_video_transfer"
        private const val NOTICE = 11809

        private fun schedule(ctx: Context, scope: String, delay: Long) {
            val extras = PersistableBundle().apply { putString(SCOPE, scope) }
            val job = JobInfo.Builder(JOB_ID, ComponentName(ctx, SavedVideoJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setMinimumLatency(delay)
                .setExtras(extras)
                .build()
            ctx.getSystemService(JobScheduler::class.java).schedule(job)
        }

        fun cancelJob(ctx: Context, binding: SourceBinding) {
            val scheduler = ctx.getSystemService(JobScheduler::class.java)
            if (scheduler.getPendingJob(JOB_ID)?.extras?.getString(SCOPE) == binding.scopeKey()) {
                scheduler.cancel(JOB_ID)
            }
        }

        fun start(ctx: Context, runtime: AndroidDeliveryRuntime) {
            if (!runtime.replayingSavedVideo()) return
            val scope = runtime.binding.scopeKey()
            // OS may stop the application or deny a foreground start after a rapid screen-off.
            schedule(ctx, scope, WINDOW_MS + 5_000)
            try {
                ctx.startForegroundService(Intent(ctx, SavedVideoTransfer::class.java).putExtra(SCOPE,scope))
            } catch (_: android.app.ForegroundServiceStartNotAllowedException) {
                schedule(ctx, scope, 0)
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var owner: AndroidDeliveryRuntime? = null
    private var lock: PowerManager.WakeLock? = null
    private var expires = 0L
    private val checkWork = object : Runnable {
        override fun run() {
            val runtime = owner
            if (runtime == null || !runtime.replayingSavedVideo()) {
                if (runtime != null && AndroidDeliveryHub.isCurrent(runtime)) cancelJob(this@SavedVideoTransfer,runtime.binding)
                stopSelf()
            } else if (SystemClock.elapsedRealtime() >= expires) {
                stopSelf() // Long offline intervals are handled by the network-constrained job.
            } else {
                handler.postDelayed(this, 250)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL,"저장 영상 재전송",NotificationManager.IMPORTANCE_LOW))
        val notice = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("미확인 영상 재전송")
            .setContentText("저장된 조각의 서버 영수증을 확인하고 있어요.")
            .setOnlyAlertOnce(true).setOngoing(true).build()
        try {
            startForeground(NOTICE, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (_: android.app.ForegroundServiceStartNotAllowedException) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val runtime = AndroidDeliveryHub.current()
        if (runtime == null || runtime.binding.scopeKey() != intent?.getStringExtra(SCOPE) || !runtime.replayingSavedVideo()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        owner = runtime
        if (lock?.isHeld != true) {
            expires = SystemClock.elapsedRealtime() + WINDOW_MS
            lock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StudentSafety:SavedVideoTransfer")
                .apply { setReferenceCounted(false); acquire(WINDOW_MS) }
        }
        handler.removeCallbacks(checkWork)
        handler.post(checkWork)
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf(startId) }
    override fun onDestroy() {
        handler.removeCallbacks(checkWork)
        lock?.let { if (it.isHeld) it.release() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null
}

/** Android owns the wake lock for a running job. A changed or paused source is never re-enabled. */
class SavedVideoJob : JobService() {
    private val io = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var active: JobParameters? = null

    override fun onStartJob(params: JobParameters): Boolean {
        active = params
        io.execute {
            var again = false
            try {
                if (active === params && AndroidDeliveryHub.restore(applicationContext)) {
                    val runtime = AndroidDeliveryHub.current()
                    if (runtime != null && runtime.binding.scopeKey() == params.extras.getString(SCOPE)
                        && active === params && runtime.resumeSavedVideoOnOpen()) {
                        val end = SystemClock.elapsedRealtime() + WINDOW_MS
                        while (active === params && runtime.replayingSavedVideo() && SystemClock.elapsedRealtime() < end) {
                            Thread.sleep(250)
                        }
                        again = runtime.replayingSavedVideo() && AndroidDeliveryHub.isCurrent(runtime)
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (e: Exception) {
                // A stale binding or corrupt queue needs operator review. Never advance its receipt.
                android.util.Log.w("SavedVideoTransfer", "Deferred replay stopped: " + e.javaClass.simpleName)
            } finally {
                handler.post {
                    if (active === params) {
                        active = null
                        jobFinished(params,again)
                    }
                }
            }
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean {
        if (active === params) active = null
        return true
    }
    override fun onDestroy() { active = null; io.shutdownNow(); super.onDestroy() }
}
