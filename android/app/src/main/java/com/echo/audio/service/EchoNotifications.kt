package com.echo.audio.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import com.echo.audio.MainActivity
import com.echo.audio.R

/**
 * Builds the ongoing-capture notification.
 *
 * Android requires a visible, non-dismissable notification for the whole life of
 * a media-projection foreground service. Echo treats that requirement as a
 * feature: the notification doubles as the remote control, carrying the address
 * to type into a browser and a one-tap Stop.
 */
class EchoNotifications(private val context: Context) {

    companion object {
        const val CHANNEL_ID = "echo_streaming"
        const val NOTIFICATION_ID = 1001

        private const val REQUEST_CONTENT = 1
        private const val REQUEST_STOP = 2
    }

    private val manager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    /**
     * Creates the channel. Idempotent, so it is safe to call on every service
     * start rather than tracking whether it has run.
     */
    fun ensureChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notification_channel_name),
            // LOW: the notification must be visible, but it is a status
            // indicator, not an alert. IMPORTANCE_LOW keeps it silent and out of
            // the heads-up queue every time a stream starts.
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.notification_channel_description)
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }

    /**
     * @param address the `http://ip:port` clients should open, or `null` while
     *   the server is still coming up.
     */
    fun build(address: String?, clientCount: Int): Notification {
        val contentIntent = PendingIntent.getActivity(
            context,
            REQUEST_CONTENT,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val stopIntent = PendingIntent.getService(
            context,
            REQUEST_STOP,
            Intent(context, StreamingService::class.java).setAction(StreamingService.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.notification_title))
            .setContentText(describe(address, clientCount))
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(
                Notification.Action.Builder(
                    // Explicitly typed null: Action.Builder is overloaded on
                    // (Icon, …) and (int, …), and a bare null is ambiguous.
                    // Actions in the shade render without an icon anyway.
                    null as Icon?,
                    context.getString(R.string.notification_stop),
                    stopIntent,
                ).build(),
            )
            .build()
    }

    fun update(address: String?, clientCount: Int) {
        manager.notify(NOTIFICATION_ID, build(address, clientCount))
    }

    private fun describe(address: String?, clientCount: Int): String = when {
        address == null -> "Starting…"
        clientCount == 0 -> "Open $address in your browser"
        clientCount == 1 -> "1 device listening · $address"
        else -> "$clientCount devices listening · $address"
    }
}
