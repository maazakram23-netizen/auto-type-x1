package com.shyam.autotypex1.core.service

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
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.shyam.autotypex1.MainActivity
import com.shyam.autotypex1.R
import com.shyam.autotypex1.domain.model.ConnectionState
import com.shyam.autotypex1.domain.repository.BluetoothRepository
import com.shyam.autotypex1.domain.repository.SettingsRepository
import com.shyam.autotypex1.domain.typing.TypingController
import com.shyam.autotypex1.domain.typing.TypingProfile
import com.shyam.autotypex1.domain.typing.TypingProgress
import com.shyam.autotypex1.domain.typing.TypingState
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class ConnectionForegroundService : Service() {

    @Inject
    lateinit var typingController: TypingController

    @Inject
    lateinit var bluetoothRepository: BluetoothRepository

    @Inject
    lateinit var settingsRepository: SettingsRepository

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var notificationManager: NotificationManager
    private var currentDeviceName = "Bluetooth Device"

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
        observeStateChanges()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_CONNECTION -> {
                currentDeviceName = intent.getStringExtra(EXTRA_DEVICE_NAME) ?: "Bluetooth Device"
                val notification = buildConnectedIdleNotification(currentDeviceName)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceCompat.startForeground(
                        this, NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            }
            ACTION_STOP_CONNECTION -> {
                serviceScope.launch {
                    val state = typingController.typingState.value
                    if (state is TypingState.Typing || state is TypingState.Paused || state is TypingState.Preparing) {
                        typingController.stopTyping()
                    }
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            ACTION_START_TYPING -> {
                val script = intent.getStringExtra(EXTRA_SCRIPT).orEmpty()
                val profileName = intent.getStringExtra(EXTRA_PROFILE_NAME) ?: "Normal"
                val seed = if (intent.hasExtra(EXTRA_SEED)) intent.getLongExtra(EXTRA_SEED, 0L) else null

                serviceScope.launch {
                    val profile = when (profileName.lowercase()) {
                        "slow" -> TypingProfile.SLOW
                        "fast" -> TypingProfile.FAST
                        "speed demon", "speed_demon" -> TypingProfile.SPEED_DEMON
                        "custom" -> settingsRepository.getSettings().profile
                        else -> TypingProfile.NORMAL
                    }
                    typingController.startTyping(
                        script = script,
                        profile = profile,
                        seed = seed,
                        scope = serviceScope
                    )
                }
            }
            ACTION_PAUSE_TYPING -> {
                serviceScope.launch { typingController.pauseTyping() }
            }
            ACTION_RESUME_TYPING -> {
                serviceScope.launch { typingController.resumeTyping() }
            }
            ACTION_STOP_TYPING -> {
                serviceScope.launch { typingController.stopTyping() }
            }
            ACTION_DISCONNECT -> {
                serviceScope.launch {
                    val state = typingController.typingState.value
                    if (state is TypingState.Typing || state is TypingState.Paused || state is TypingState.Preparing) {
                        typingController.stopTyping()
                    }
                    bluetoothRepository.disconnect()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {}

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        CoroutineScope(Dispatchers.IO).launch {
            bluetoothRepository.releaseAllKeys()
        }
    }

    private fun observeStateChanges() {
        var lastNotifyTime = 0L
        var lastProgressPct = -1

        serviceScope.launch {
            combine(
                typingController.typingState,
                typingController.progress,
                bluetoothRepository.observeConnectionState()
            ) { typingState, progress, connState ->
                Triple(typingState, progress, connState)
            }.collect { (typingState, progress, connState) ->
                val deviceName = (connState as? ConnectionState.Connected)?.deviceName ?: currentDeviceName

                when {
                    connState is ConnectionState.Disconnected -> {
                        val ts = typingController.typingState.value
                        if (ts is TypingState.Typing || ts is TypingState.Paused || ts is TypingState.Preparing) {
                            typingController.stopTyping()
                        }
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                    typingState is TypingState.Preparing -> {
                        lastNotifyTime = 0L
                        lastProgressPct = -1
                        notificationManager.notify(
                            NOTIFICATION_ID,
                            buildTypingNotification(deviceName, "Preparing...", "Starting typing session • $deviceName", 0, false)
                        )
                    }
                    typingState is TypingState.Typing -> {
                        val now = System.currentTimeMillis()
                        val currentPct = progress.percentage.toInt()
                        if (now - lastNotifyTime >= 500L || currentPct - lastProgressPct >= 2 || lastProgressPct < 0) {
                            lastNotifyTime = now
                            lastProgressPct = currentPct
                            notificationManager.notify(
                                NOTIFICATION_ID,
                                buildTypingNotification(deviceName, "Typing in Progress ($currentPct%)", "${progress.currentCharIndex} / ${progress.totalChars} chars • $deviceName", currentPct, false)
                            )
                        }
                    }
                    typingState is TypingState.Paused -> {
                        lastNotifyTime = 0L
                        val currentPct = progress.percentage.toInt()
                        lastProgressPct = currentPct
                        notificationManager.notify(
                            NOTIFICATION_ID,
                            buildTypingNotification(deviceName, "Typing Paused ($currentPct%)", "${progress.currentCharIndex} / ${progress.totalChars} chars • $deviceName", currentPct, true)
                        )
                    }
                    connState is ConnectionState.Connected -> {
                        lastNotifyTime = 0L
                        lastProgressPct = -1
                        notificationManager.notify(
                            NOTIFICATION_ID,
                            buildConnectedIdleNotification(deviceName)
                        )
                    }
                }
            }
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationChannel.IMPORTANCE_LOW).apply {
            description = "Maintains Bluetooth HID connection and shows typing progress"
            setSound(null, null)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildConnectedIdleNotification(deviceName: String): Notification {
        val openAppPendingIntent = createOpenAppPendingIntent()
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Connected to $deviceName")
            .setContentText("Ready to type • Tap to open")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openAppPendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .setProgress(0, 0, false)
            .build()
    }

    private fun buildTypingNotification(deviceName: String, title: String, text: String, progressPercent: Int, isPaused: Boolean): Notification {
        val openAppPendingIntent = createOpenAppPendingIntent()

        val pauseIntent = Intent(this, TypingActionReceiver::class.java).apply { action = TypingActionReceiver.ACTION_PAUSE }
        val pausePendingIntent = PendingIntent.getBroadcast(this, REQUEST_CODE_PAUSE, pauseIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        val resumeIntent = Intent(this, TypingActionReceiver::class.java).apply { action = TypingActionReceiver.ACTION_RESUME }
        val resumePendingIntent = PendingIntent.getBroadcast(this, REQUEST_CODE_RESUME, resumeIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        val stopIntent = Intent(this, TypingActionReceiver::class.java).apply { action = TypingActionReceiver.ACTION_STOP }
        val stopPendingIntent = PendingIntent.getBroadcast(this, REQUEST_CODE_STOP, stopIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openAppPendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .addAction(
                if (isPaused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
                if (isPaused) "Resume" else "Pause",
                if (isPaused) resumePendingIntent else pausePendingIntent
            )
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPendingIntent)

        if (progressPercent in 0..100) {
            builder.setProgress(100, progressPercent, false)
        }
        return builder.build()
    }

    private fun createOpenAppPendingIntent(): PendingIntent {
        val openAppIntent = Intent(this, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP }
        return PendingIntent.getActivity(this, REQUEST_CODE_OPEN_APP, openAppIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    companion object {
        const val NOTIFICATION_ID = 2001
        const val CHANNEL_ID = "autotype_connection_channel"
        const val CHANNEL_NAME = "Connection Service"

        const val ACTION_START_CONNECTION = "com.shyam.autotypex1.action.START_CONNECTION"
        const val ACTION_STOP_CONNECTION = "com.shyam.autotypex1.action.STOP_CONNECTION"
        const val ACTION_START_TYPING = "com.shyam.autotypex1.action.START_TYPING"
        const val ACTION_PAUSE_TYPING = "com.shyam.autotypex1.action.PAUSE_TYPING"
        const val ACTION_RESUME_TYPING = "com.shyam.autotypex1.action.RESUME_TYPING"
        const val ACTION_STOP_TYPING = "com.shyam.autotypex1.action.STOP_TYPING"
        const val ACTION_DISCONNECT = "com.shyam.autotypex1.action.DISCONNECT"

        const val EXTRA_DEVICE_NAME = "extra_device_name"
        const val EXTRA_SCRIPT = "extra_script"
        const val EXTRA_PROFILE_NAME = "extra_profile_name"
        const val EXTRA_SEED = "extra_seed"

        private const val REQUEST_CODE_OPEN_APP = 0
        private const val REQUEST_CODE_STOP = 1
        private const val REQUEST_CODE_PAUSE = 2
        private const val REQUEST_CODE_RESUME = 3

        fun startConnection(context: Context, deviceName: String) {
            val intent = Intent(context, ConnectionForegroundService::class.java).apply {
                action = ACTION_START_CONNECTION
                putExtra(EXTRA_DEVICE_NAME, deviceName)
            }
            context.startForegroundService(intent)
        }

        fun stopConnection(context: Context) {
            val intent = Intent(context, ConnectionForegroundService::class.java).apply { action = ACTION_STOP_CONNECTION }
            try { context.startService(intent) } catch (_: Exception) {}
        }

        fun startTyping(context: Context, script: String, profileName: String = "Normal", seed: Long? = null) {
            val intent = Intent(context, ConnectionForegroundService::class.java).apply {
                action = ACTION_START_TYPING
                putExtra(EXTRA_SCRIPT, script)
                putExtra(EXTRA_PROFILE_NAME, profileName)
                if (seed != null) putExtra(EXTRA_SEED, seed)
            }
            context.startService(intent)
        }

        fun pause(context: Context) {
            val intent = Intent(context, ConnectionForegroundService::class.java).apply { action = ACTION_PAUSE_TYPING }
            context.startService(intent)
        }

        fun resume(context: Context) {
            val intent = Intent(context, ConnectionForegroundService::class.java).apply { action = ACTION_RESUME_TYPING }
            context.startService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, ConnectionForegroundService::class.java).apply { action = ACTION_STOP_TYPING }
            context.startService(intent)
        }
    }
}   
