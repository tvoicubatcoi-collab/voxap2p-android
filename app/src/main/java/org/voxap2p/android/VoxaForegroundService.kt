package org.voxap2p.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

class VoxaForegroundService : Service() {

    companion object {
        const val ACTION_START_CALL = "org.voxap2p.action.START_CALL"
        const val ACTION_START_SCREEN = "org.voxap2p.action.START_SCREEN"
        const val ACTION_STOP = "org.voxap2p.action.STOP"
        private const val CHANNEL_ID = "voxap2p_call_channel"
        private const val NOTIF_ID = 4201

        @Volatile
        var onScreenServiceReady: (() -> Unit)? = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_SCREEN -> {
                val notif = buildNotification("Идёт голосовой звонок и стрим экрана")
                val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                }
                ServiceCompat.startForeground(this, NOTIF_ID, notif, type)
                onScreenServiceReady?.invoke()
                onScreenServiceReady = null
            }
            else -> {
                val notif = buildNotification("Активный голосовой канал VoxaP2P")
                val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    0
                }
                ServiceCompat.startForeground(this, NOTIF_ID, notif, type)
            }
        }
        return START_STICKY
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "VoxaP2P Call", NotificationManager.IMPORTANCE_LOW)
            )
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("VoxaP2P")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_voxa)
            .setOngoing(true)
            .build()
    }
}
