package org.powerkettle.app

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keeps the process, and with it the [Recorder], in the foreground from the connection to its
 * end: with the screen off, with the app closed. When Android restarts it after killing the
 * process it goes on with the session that was being recorded.
 */
class RecorderService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val wakeLock by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "powerkettle:session")
            .apply { setReferenceCounted(false) }
    }

    /** A command has been carried out since this service began: from then on it ends when the recorder is idle. */
    private var commanded = false
    private var lastStartId = 0

    /** The alert about a problem is shown; null: not known, one may be left from before a kill. */
    private var alerted: Boolean? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Recorder.init(this)
        createChannels(notifications)
        scope.launch {
            Recorder.state.collect {
                show(it)
                delay(NOTIFY_MS) // Android drops updates that come faster than a few a second
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val done = { scope.launch { commanded = true; show(Recorder.state.value) }; Unit }
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification(Recorder.state.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } catch (e: ForegroundServiceStartNotAllowedException) {
            return refused()
        } catch (e: SecurityException) { // the Bluetooth permission was taken away
            return refused()
        }
        when (intent?.action) {
            ACTION_CONNECT -> Recorder.connect(intent.getBooleanExtra(EXTRA_SIMULATED, false), done)
            ACTION_CONTINUE -> Recorder.continueSession(intent.getStringExtra(EXTRA_ID) ?: "", done)
            ACTION_STOP -> Recorder.command(done) { it.stop() }
            // Restarted by Android after the process died.
            null -> Recorder.continueInterrupted(done)
        }
        return START_STICKY
    }

    /** Android does not let the service run: a session cut off by a kill waits for the lifter. */
    private fun refused(): Int {
        Recorder.ifInterrupted { notifications.notify(INTERRUPTED_ID, interrupted()) }
        stopSelf()
        return START_NOT_STICKY
    }

    /** The app was swiped away: the link is kept only for a session. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (Recorder.state.value.session == null) Recorder.command { it.disconnect() }
    }

    override fun onDestroy() {
        scope.cancel()
        notifications.cancel(PROBLEM_ID)
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }

    private fun end() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(lastStartId) // not if another start is on its way
    }

    private fun show(state: RecorderState) {
        // Renewed at every update; the limit is for a recorder that has hung.
        if (state.session != null) wakeLock.acquire(WAKE_MS) else if (wakeLock.isHeld) wakeLock.release()
        alert(problemAlert(state))
        if (state.busy) {
            notifications.notify(NOTIFICATION_ID, notification(state))
        } else if (commanded) {
            end()
        }
    }

    /** A notification of its own: Android plays no sound when the quiet, running one is updated. */
    private fun alert(problem: String?) {
        if (alerted == (problem != null)) return
        alerted = problem != null
        if (problem == null) return notifications.cancel(PROBLEM_ID)
        notifications.notify(
            PROBLEM_ID,
            NotificationCompat.Builder(this, CHANNEL_PROBLEM)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("NOT recording")
                .setContentText(problem)
                .setContentIntent(openApp())
                .build(),
        )
    }

    private fun notification(state: RecorderState): Notification {
        val p = state.session
        val now = Recorder.nowMs()
        val title = when {
            p == null -> "PowerKettle"
            state.storageProblem != null -> "NOT recording: storage problem"
            else -> "Recording ${clock((now - p.startedMs) / 1000)}"
        }
        val lines = listOf(linkText(state, now)) + (p?.let(::lossLines) ?: emptyList())
        val builder = NotificationCompat.Builder(this, CHANNEL_RECORDING)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (state.simulated) "$title (simulated box)" else title)
            .setContentText(lines.first())
            .setStyle(NotificationCompat.BigTextStyle().bigText(lines.joinToString("\n")))
            .setContentIntent(openApp())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (p != null && !p.stopping) {
            val stop = PendingIntent.getService(
                this, 1, Intent(this, RecorderService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(0, "Stop", stop)
        }
        return builder.build()
    }

    private fun interrupted(): Notification = NotificationCompat.Builder(this, CHANNEL_PROBLEM)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle("Recording interrupted")
        .setContentText("Open the app to go on. The box keeps about 9 minutes.")
        .setContentIntent(openApp())
        .setAutoCancel(true)
        .build()

    private fun openApp(): PendingIntent =
        PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    companion object {
        private const val ACTION_CONNECT = "connect"
        private const val ACTION_CONTINUE = "continue"
        private const val ACTION_STOP = "stop"
        private const val EXTRA_SIMULATED = "simulated"
        private const val EXTRA_ID = "id"
        private const val CHANNEL_RECORDING = "recording"
        private const val CHANNEL_PROBLEM = "problem"
        private const val NOTIFICATION_ID = 1
        private const val INTERRUPTED_ID = 2
        private const val PROBLEM_ID = 3
        private const val NOTIFY_MS = 1000L
        private const val WAKE_MS = 10 * 60_000L

        private fun createChannels(m: NotificationManager) {
            m.createNotificationChannel(NotificationChannel(CHANNEL_RECORDING, "Recording", NotificationManager.IMPORTANCE_LOW))
            m.createNotificationChannel(NotificationChannel(CHANNEL_PROBLEM, "Recording problems", NotificationManager.IMPORTANCE_HIGH))
        }

        /** From the screen only: Android lets an app in front start this service. */
        fun connect(context: Context, simulated: Boolean) = ContextCompat.startForegroundService(
            context,
            Intent(context, RecorderService::class.java).setAction(ACTION_CONNECT).putExtra(EXTRA_SIMULATED, simulated),
        )

        fun continueSession(context: Context, id: String) = ContextCompat.startForegroundService(
            context,
            Intent(context, RecorderService::class.java).setAction(ACTION_CONTINUE).putExtra(EXTRA_ID, id),
        )
    }
}
