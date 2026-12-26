package com.raytunes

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
import android.os.PowerManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Where ROM reads and writes run: an app-wide scope, not the screen's. Closing or swiping away the
 * screen must never cancel a write halfway (that can leave the ECU without a working ROM), so the job
 * lives here and finishes on its own; [running] says one is in progress, so a reopened screen doesn't
 * try to use the cable at the same time.
 */
object RomJobs {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** What's running ("Writing ROM"), or null. */
    val running = MutableStateFlow<String?>(null)
}

/**
 * A foreground service held for the length of a ROM read or write. While it runs Android doesn't kill
 * the app for memory (it did, in the background, before) and a partial wake lock keeps the CPU — and
 * so the USB / Bluetooth link — awake with the screen off. Shows the job's progress as a notification.
 * It does no work itself: the job runs in [RomJobs.scope].
 */
class RomJobService : Service() {

    companion object {
        private const val CHANNEL = "rom_jobs"
        private const val NOTIFICATION_ID = 4711
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_PERCENT = "percent"
        /** A write is minutes long; this only guards against a lock that's never released. */
        private const val WAKE_LOCK_MAX_MS = 60L * 60 * 1000
        private val shouldBeRunning = AtomicBoolean(false)

        fun start(context: Context, title: String) {
            shouldBeRunning.set(true)
            val i = Intent(context, RomJobService::class.java).putExtra(EXTRA_TITLE, title).putExtra(EXTRA_TEXT, "Starting…")
            ContextCompat.startForegroundService(context, i)
        }

        /** Updates the notification (cheap: call it when the percent changes, not every block). */
        fun update(context: Context, title: String, text: String, percent: Int?) {
            if (!shouldBeRunning.get()) return
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            runCatching { nm.notify(NOTIFICATION_ID, notification(context, title, text, percent)) }
        }

        fun stop(context: Context) {
            shouldBeRunning.set(false)
            context.stopService(Intent(context, RomJobService::class.java))
        }

        private fun notification(context: Context, title: String, text: String, percent: Int?): Notification {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm?.getNotificationChannel(CHANNEL) == null) {
                nm?.createNotificationChannel(
                    NotificationChannel(CHANNEL, "ROM read / write", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "Shown while a ROM is being read or written, so it isn't interrupted."
                    },
                )
            }
            val open = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            return Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_tab_tune)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText("$text\nKeep the cable connected and the ECU powered until it's done."))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .apply { if (percent != null) setProgress(100, percent.coerceIn(0, 100), false) else setProgress(0, 0, true) }
                .build()
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "RayTuned"
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "Working…"
        val percent = intent?.takeIf { it.hasExtra(EXTRA_PERCENT) }?.getIntExtra(EXTRA_PERCENT, 0)
        val n = notification(this, title, text, percent)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
        if (!shouldBeRunning.get()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (wakeLock?.isHeld != true) {
            wakeLock = (wakeLock ?: getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RayTuned:RomJob")
                ?.apply { setReferenceCounted(false) })
                ?.apply { acquire(WAKE_LOCK_MAX_MS) }
        }
        // If Android ever restarts the service on its own, there's no job to resume: don't come back.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // Stopping the service should already drop its foreground notification, but [update] also
        // posts to the same ID directly via NotificationManager — on some OEM skins (seen on a Samsung
        // One UI phone) that leaves a stuck "Reading ROM" notification behind once the job finishes, so
        // it's removed explicitly rather than relying on that happening on its own.
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
        }
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
        runCatching { wakeLock?.release() }
        wakeLock = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
