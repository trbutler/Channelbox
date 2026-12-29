package io.github.trbutler.cablebox.inline

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log

/**
 * Keeps the Spectrum web session warm ("on tap") so tuning from the Cablebox
 * guide is a page switch, not a cold launch. Foreground service with a
 * media-playback type: keeping a TV source ready is exactly its job.
 * Started by Cablebox at guide start (ACTION_PREWARM) and by the player
 * activity itself.
 */
class WarmService : Service() {
    companion object {
        const val ACTION_PREWARM = "io.github.trbutler.cablebox.inline.PREWARM"
        private const val TAG = "InlinePlayer"
    }

    override fun onCreate() {
        super.onCreate()
        // A channel is required: without one the notification is invalid and
        // the system kills the process with CannotPostForegroundServiceNotification.
        val channel = android.app.NotificationChannel(
            "warm", "Cablebox warm service", android.app.NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(android.app.NotificationManager::class.java)?.createNotificationChannel(channel)
        val notif = Notification.Builder(this, "warm")
            .setContentTitle("Cablebox")
            .setContentText("Spectrum is on tap")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()
        startForeground(1, notif)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val key = intent?.let {
            InlineTuneContract.parseTarget(
                providerExtra = it.getStringExtra(InlinePlayerActivity.EXTRA_PROVIDER),
                providerRefExtra = it.getStringExtra(InlinePlayerActivity.EXTRA_PROVIDER_REF),
                yttIdExtra = it.getStringExtra(InlinePlayerActivity.EXTRA_YTT_ID),
                tmsidExtra = it.getLongExtra(InlinePlayerActivity.EXTRA_TMSID, 0L),
            )
        } ?: InlineTuneContract.TuneKey(
            InlineTuneContract.PROVIDER_SPECTRUM,
            InlineTuneContract.DEFAULT_SPECTRUM_TMSID.toString(),
        )
        Log.i(TAG, "WarmService start, prewarm ${key.provider}:${key.ref}")
        WarmSession.ensure(application, key)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
