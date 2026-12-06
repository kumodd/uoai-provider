package com.uoai.provider.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.uoai.provider.MainActivity
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Foreground service that keeps the loopback API alive while the user has started the provider.
 * It is only started by an explicit user action (dashboard Start button).
 */
@AndroidEntryPoint
class ProviderService : Service() {
    @Inject lateinit var controller: ServerController
    @Inject lateinit var modelManager: com.uoai.inference.ModelManager
    @Inject lateinit var settingsRepo: com.uoai.inference.InferenceSettingsRepository
    @Inject @com.uoai.provider.di.AppScope lateinit var appScope: kotlinx.coroutines.CoroutineScope
    private var stateObserverJob: kotlinx.coroutines.Job? = null
    private var sawActiveModel = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val action = intent?.action

        // Android requires startForeground immediately after every startForegroundService() call.
        startForeground(NOTIF_ID, buildStatusNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        isServiceActive = true

        when (action) {
            ACTION_STOP -> {
                prefs.edit()
                    .putBoolean(KEY_KEEP_SERVER, false)
                    .putBoolean(KEY_USER_SERVER, false)
                    .putBoolean(KEY_USER_STOPPED_SERVER, false)
                    .putBoolean(KEY_KEEP_LLM, false)
                    .apply()
                scope.launch {
                    runCatching { controller.server.stop() }
                    stopForegroundAndSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_UNLOAD_AND_STOP -> {
                prefs.edit()
                    .putBoolean(KEY_KEEP_SERVER, false)
                    .putBoolean(KEY_USER_SERVER, false)
                    .putBoolean(KEY_USER_STOPPED_SERVER, false)
                    .putBoolean(KEY_KEEP_LLM, false)
                    .apply()
                appScope.launch {
                    runCatching { controller.server.stop() }
                    runCatching { modelManager.unload() }
                    stopForegroundAndSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_STOP_SERVER_ONLY -> {
                prefs.edit()
                    .putBoolean(KEY_KEEP_SERVER, false)
                    .putBoolean(KEY_USER_SERVER, false)
                    .putBoolean(KEY_USER_STOPPED_SERVER, true)
                    .apply()
                scope.launch {
                    runCatching { controller.server.stop() }
                    if (isModelActiveState(modelManager.status.value.state)) {
                        refreshNotification()
                    } else {
                        stopForegroundAndSelf()
                    }
                }
                return START_STICKY
            }
            ACTION_ENSURE_MODEL_HOST -> {
                val explicitStopOnly = prefs.getBoolean(KEY_USER_STOPPED_SERVER, false)
                prefs.edit()
                    .putBoolean(KEY_KEEP_LLM, true)
                    .putBoolean(KEY_KEEP_SERVER, !explicitStopOnly)
                    .apply()
            }
            else -> {
                if (intent != null) {
                    prefs.edit()
                        .putBoolean(KEY_KEEP_SERVER, true)
                        .putBoolean(KEY_USER_SERVER, true)
                        .putBoolean(KEY_USER_STOPPED_SERVER, false)
                        .apply()
                }
            }
        }

        ensureStateObserver()
        val keepServer = prefs.getBoolean(KEY_KEEP_SERVER, true)
        val keepLlm = prefs.getBoolean(KEY_KEEP_LLM, false)
        appScope.launch {
            if (keepServer) {
                runCatching { controller.server.start() }
            }
            // If Android killed & restarted this sticky service (intent == null), restore the loaded LLM.
            if (intent == null && keepLlm && !isModelActiveState(modelManager.status.value.state)) {
                runCatching { modelManager.load(settingsRepo.settings.value.toLoadConfig()) }
            }
            refreshNotification()
            val err = controller.server.lastError.value
            if (err != null && !isModelActiveState(modelManager.status.value.state)) {
                prefs.edit()
                    .putBoolean(KEY_KEEP_SERVER, false)
                    .putBoolean(KEY_USER_SERVER, false)
                    .apply()
                stopForegroundAndSelf()
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep serving local AI + loaded LLM in background even after MainActivity is swiped from Recents.
        refreshNotification()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isServiceActive = false
        stateObserverJob?.cancel()
        stateObserverJob = null
        appScope.launch {
            runCatching { controller.server.stop() }
        }
        scope.cancel()
        super.onDestroy()
    }

    private fun stopForegroundAndSelf() {
        isServiceActive = false
        stateObserverJob?.cancel()
        stateObserverJob = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun ensureStateObserver() {
        if (stateObserverJob?.isActive == true) return
        stateObserverJob = appScope.launch {
            kotlinx.coroutines.flow.combine(
                controller.server.running,
                modelManager.status,
            ) { serverRunning, modelStatus ->
                serverRunning to modelStatus
            }.collect { (serverRunning, modelStatus) ->
                val activeModel = isModelActiveState(modelStatus.state)
                if (activeModel) sawActiveModel = true
                val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                val keepLlm = prefs.getBoolean(KEY_KEEP_LLM, false)
                val userServer = prefs.getBoolean(KEY_USER_SERVER, false)
                if (modelStatus.state == com.uoai.inference.ModelState.READY) {
                    prefs.edit().putBoolean(KEY_KEEP_LLM, true).apply()
                } else if (
                    modelStatus.state == com.uoai.inference.ModelState.UNLOADING ||
                    (modelStatus.state == com.uoai.inference.ModelState.ERROR && sawActiveModel)
                ) {
                    prefs.edit().putBoolean(KEY_KEEP_LLM, false).apply()
                }
                val keepLlmAfter = prefs.getBoolean(KEY_KEEP_LLM, false)
                refreshNotification(serverRunning, modelStatus)
                if (sawActiveModel && !activeModel && !keepLlmAfter && !userServer) {
                    sawActiveModel = false
                    runCatching { controller.server.stop() }
                    stopForegroundAndSelf()
                }
            }
        }
    }

    private fun refreshNotification(
        serverRunning: Boolean = controller.server.running.value,
        modelStatus: com.uoai.inference.ModelStatus = modelManager.status.value,
    ) {
        if (!isServiceActive) return
        val nm = getSystemService(android.app.NotificationManager::class.java) ?: return
        nm.notify(NOTIF_ID, buildStatusNotification(serverRunning, modelStatus))
    }

    private fun buildStatusNotification(
        serverRunning: Boolean = controller.server.running.value,
        modelStatus: com.uoai.inference.ModelStatus = modelManager.status.value,
    ): android.app.Notification {
        val base = notification()
        val modelName = modelStatus.model?.name ?: "LLM"
        val body = when (modelStatus.state) {
            com.uoai.inference.ModelState.READY,
            com.uoai.inference.ModelState.GENERATING ->
                if (serverRunning) "$modelName loaded · Serving 127.0.0.1:8765"
                else "$modelName loaded in RAM · API paused"
            com.uoai.inference.ModelState.LOADING ->
                if (serverRunning) "Loading $modelName · API 127.0.0.1:8765"
                else "Loading $modelName…"
            else -> "API listening on 127.0.0.1:8765 · LLM & Speech"
        }
        val builder = android.app.Notification.Builder(this, base.channelId)
            .setSmallIcon(base.smallIcon)
            .setContentTitle("UOAIP Local AI Layer")
            .setContentText(body)
            .setContentIntent(base.contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (isModelActiveState(modelStatus.state)) {
            if (!serverRunning) {
                val startApiPi = PendingIntent.getService(
                    this,
                    2,
                    Intent(this, ProviderService::class.java),
                    PendingIntent.FLAG_IMMUTABLE,
                )
                builder.addAction(
                    android.app.Notification.Action.Builder(null as android.graphics.drawable.Icon?, "Resume API", startApiPi).build(),
                )
            }
            val unloadPi = PendingIntent.getService(
                this,
                3,
                Intent(this, ProviderService::class.java).setAction(ACTION_UNLOAD_AND_STOP),
                PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(
                android.app.Notification.Action.Builder(null as android.graphics.drawable.Icon?, "Unload", unloadPi).build(),
            )
        } else {
            val stopPi = PendingIntent.getService(
                this,
                1,
                Intent(this, ProviderService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(
                android.app.Notification.Action.Builder(null as android.graphics.drawable.Icon?, "Stop", stopPi).build(),
            )
        }
        return builder.build()
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Provider status", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, ProviderService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(com.uoai.provider.R.drawable.ic_stat_uoai)
            .setContentTitle("UOAI Provider")
            .setContentText("API listening on 127.0.0.1:8765 · LLM & Speech")
            .setContentIntent(open).setOngoing(true)
            .addAction(0, "Stop", stop).build()
    }

    companion object {
        const val ACTION_STOP = "com.uoai.provider.STOP"
        private const val CHANNEL = "provider"
        private const val NOTIF_ID = 1
        private const val PREFS_NAME = "uoai_service_state"
        private const val KEY_KEEP_SERVER = "keep_server"
        private const val KEY_USER_SERVER = "user_server"
        private const val KEY_USER_STOPPED_SERVER = "user_stopped_server"
        private const val KEY_KEEP_LLM = "keep_llm"
        private const val ACTION_ENSURE_MODEL_HOST = "com.uoai.provider.ENSURE_MODEL_HOST"
        private const val ACTION_STOP_SERVER_ONLY = "com.uoai.provider.STOP_SERVER_ONLY"
        private const val ACTION_UNLOAD_AND_STOP = "com.uoai.provider.UNLOAD_AND_STOP"

        @Volatile private var isServiceActive: Boolean = false

        private fun isModelActiveState(state: com.uoai.inference.ModelState): Boolean =
            state == com.uoai.inference.ModelState.LOADING ||
                state == com.uoai.inference.ModelState.READY ||
                state == com.uoai.inference.ModelState.GENERATING

        fun start(c: Context) = c.startForegroundService(Intent(c, ProviderService::class.java))

        fun ensureModelHosted(c: Context) {
            c.startForegroundService(
                Intent(c, ProviderService::class.java).setAction(ACTION_ENSURE_MODEL_HOST),
            )
        }

        fun markModelUnloadRequested(c: Context) {
            c.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_KEEP_LLM, false)
                .apply()
        }

        fun stopServerOnly(c: Context) {
            if (!isServiceActive) {
                c.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_KEEP_SERVER, false)
                    .putBoolean(KEY_USER_SERVER, false)
                    .putBoolean(KEY_USER_STOPPED_SERVER, true)
                    .apply()
                return
            }
            c.startService(Intent(c, ProviderService::class.java).setAction(ACTION_STOP_SERVER_ONLY))
        }

        fun stop(c: Context) {
            if (!isServiceActive) {
                c.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_KEEP_SERVER, false)
                    .putBoolean(KEY_USER_SERVER, false)
                    .putBoolean(KEY_KEEP_LLM, false)
                    .apply()
                return
            }
            c.startService(Intent(c, ProviderService::class.java).setAction(ACTION_STOP))
        }
    }
}
