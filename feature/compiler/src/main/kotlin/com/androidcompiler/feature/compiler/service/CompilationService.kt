package com.androidcompiler.feature.compiler.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.androidcompiler.toolchain.jobs.BuildJobManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Keeps the app in the foreground while a build (or a tool install) runs, so
 * Android does not pause or stop it, and shows the progress with a Cancel
 * button. The work itself is done by [BuildJobManager]; this only follows it.
 */
@AndroidEntryPoint
class CompilationService : Service() {

    @Inject lateinit var jobs: BuildJobManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var follower: Job? = null
    private var lastText = ""

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(CHANNEL_ID, "Builds", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Shows the progress of a running build"
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            // The notification is about the build that is running now; builds
            // waiting behind it (another app's, say) are left alone.
            jobs.jobs.value.values.filter { it.state == BuildJobManager.State.RUNNING }.forEach { jobs.cancel(it.id) }
        }
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification("Starting…", 0f),
                if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
            )
        } catch (e: Exception) {
            // Android refuses a foreground start from the background unless the
            // app is exempt from battery optimisation. The build still runs.
            Log.w(TAG, "could not enter the foreground", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (follower == null) follower = scope.launch { follow() }
        return START_NOT_STICKY
    }

    private suspend fun follow() {
        // Give the job that started us a moment to reach the queue.
        delay(500)
        combine(jobs.jobs, jobs.preparing) { all, preparing -> all to preparing }.collect { (all, preparing) ->
            val active = all.values.firstOrNull { it.state == BuildJobManager.State.RUNNING }
                ?: all.values.firstOrNull { it.state == BuildJobManager.State.QUEUED }
            when {
                active != null -> show("${active.label}: ${active.step.ifEmpty { "starting" }}", active.progress)
                preparing != null -> show("Installing build tools", preparing)
                else -> {
                    ServiceCompat.stopForeground(this@CompilationService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private fun show(text: String, progress: Float) {
        val line = "$text ${(progress * 100).toInt()}%"
        if (line == lastText) return
        lastText = line
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text, progress))
    }

    private fun notification(text: String, progress: Float): Notification {
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, CompilationService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Android Compiler")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setProgress(100, (progress * 100).toInt(), progress <= 0f)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Cancel", cancel)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /** Connects [BuildJobManager] to this service. Set once, when the app starts. */
    class Host(private val context: Context) : BuildJobManager.Host {
        override fun onBuildActive(title: String) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, CompilationService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "foreground service not allowed right now; building without it", e)
            }
        }

        override fun onBuildIdle() = Unit   // the service stops itself
    }

    companion object {
        private const val TAG = "ACBuild"
        const val CHANNEL_ID = "compilation_channel"
        const val NOTIFICATION_ID = 1
        const val ACTION_CANCEL = "com.androidcompiler.action.CANCEL_BUILD"
    }
}
