package com.m15.gptlive

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest

class TranslationService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val session get() = ServiceLocator.session
    private var observer: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            session.stopSession()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == REVERSE) {
            if (!session.ui.value.sessionActive) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            // Keep the foreground service alive while replacing the entire Live context.
            if (session.ui.value.connected) {
                observer?.cancel()
                session.stopSession()
                session.setOptions(session.options.value.reversed())
            }
        }
        val channel = "translation"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel, "Голосовой перевод", NotificationManager.IMPORTANCE_LOW))
        val immutable = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), immutable)
        val stop = PendingIntent.getService(this, 1, Intent(this, TranslationService::class.java).setAction(STOP), immutable)
        val notification = NotificationCompat.Builder(this, channel)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentTitle("Голосовой перевод")
            .setContentText(session.options.value.direction)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(android.R.drawable.ic_media_pause, "Остановить", stop).build()
        try {
            ServiceCompat.startForeground(this, 1, notification,
                if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
            session.startSession()
            observer?.cancel()
            observer = scope.launch {
                session.ui.collectLatest { if (!it.sessionActive) stopSelfResult(startId) }
            }
        } catch (e: RuntimeException) {
            session.stopSession()
            session.reportError(e.localizedMessage ?: "Не удалось запустить микрофонный сервис")
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        session.stopSession()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val REVERSE = "com.m15.gptlive.REVERSE_TRANSLATION"
        private const val STOP = "com.m15.gptlive.STOP_TRANSLATION"
    }
}
