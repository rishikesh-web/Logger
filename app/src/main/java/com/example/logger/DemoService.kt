package com.example.logger

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Foreground service for the live demo: feeds sensors into a [ContextClassifier] and sets the
 * ringer mode for the detected context. Uses the same foreground service + partial wake lock
 * pattern as [SensorLoggingService] so classification keeps running with the screen off.
 *
 * The user's original ringer mode is restored when the demo stops.
 */
class DemoService : Service(), SensorEventListener {

    /** [applied] is false when the mode could not be set; [note] says why. */
    data class RingerStatus(val mode: Int, val applied: Boolean, val note: String? = null)

    data class State(
        val running: Boolean = false,
        val current: Classification? = null,
        /** Newest first, at most [HISTORY_SIZE]. */
        val history: List<Classification> = emptyList(),
        val ringer: RingerStatus? = null,
        val proximityMaxRange: Float = Float.NaN,
        val missingSensors: List<String> = emptyList(),
    )

    companion object {
        private const val TAG = "ContextDemo"
        private const val CHANNEL_ID = "demo"
        private const val NOTIFICATION_ID = 2
        const val HISTORY_SIZE = 10

        private val _state = MutableStateFlow(State())
        val state: StateFlow<State> get() = _state

        fun start(context: Context) {
            context.startForegroundService(Intent(context, DemoService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, DemoService::class.java))
        }

        /** Placeholder notification policy: the ringer mode for each context. Null = leave as is. */
        fun ringerModeFor(label: ContextLabel): Int? = when (label) {
            ContextLabel.POCKET -> AudioManager.RINGER_MODE_VIBRATE // felt, not seen
            ContextLabel.TABLE -> AudioManager.RINGER_MODE_NORMAL // neither felt nor seen: ring
            ContextLabel.HAND_ACTIVE -> AudioManager.RINGER_MODE_SILENT // user is looking at the screen
            ContextLabel.HAND_IDLE -> AudioManager.RINGER_MODE_VIBRATE
            ContextLabel.UNKNOWN -> null
        }

        fun ringerModeName(mode: Int) = when (mode) {
            AudioManager.RINGER_MODE_NORMAL -> "Ring"
            AudioManager.RINGER_MODE_VIBRATE -> "Vibrate"
            AudioManager.RINGER_MODE_SILENT -> "Silent"
            else -> "?"
        }
    }

    private lateinit var sensorManager: SensorManager
    private lateinit var audioManager: AudioManager
    private lateinit var notificationManager: NotificationManager
    private var sensorThread: HandlerThread? = null
    private var classifier: ContextClassifier? = null
    private var wakeLock: PowerManager.WakeLock? = null
    /** Ringer mode before the demo first changed it; touched only on the sensor thread until stop. */
    private var originalRingerMode: Int? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        notificationManager = getSystemService(NotificationManager::class.java)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        if (classifier == null) startDemo()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopDemo()
        super.onDestroy()
    }

    @SuppressLint("WakelockTimeout") // Released in stopDemo(), which onDestroy() always calls.
    private fun startDemo() {
        val sensors = SensorLoggingService.SENSORS.keys.mapNotNull { sensorManager.getDefaultSensor(it) }
        val missing = SensorLoggingService.SENSORS
            .filterKeys { type -> sensors.none { it.type == type } }.values.toList()
        missing.forEach { Log.w(TAG, "Sensor unavailable: $it") }
        val maxRange = sensors.find { it.type == Sensor.TYPE_PROXIMITY }?.maximumRange ?: Float.NaN
        Log.i(TAG, "Proximity maximumRange = $maxRange")

        // Assigned before the thread starts, so the sensor thread sees it.
        val c = ContextClassifier(maxRange).apply { onClassified = ::onClassified }
        classifier = c
        _state.value = State(running = true, proximityMaxRange = maxRange, missingSensors = missing)

        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Logger:demo")
            .apply { acquire() }

        val thread = HandlerThread("ContextDemo").apply { start() }
        sensorThread = thread
        val handler = Handler(thread.looper)
        for (sensor in sensors) {
            sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME, handler)
        }
        handler.post { c.start(handler) }
    }

    private fun stopDemo() {
        sensorManager.unregisterListener(this)
        classifier?.stop()
        sensorThread?.let {
            it.quitSafely()
            it.join()
        }
        sensorThread = null
        classifier = null

        originalRingerMode?.let {
            try {
                audioManager.ringerMode = it
            } catch (e: SecurityException) {
                Log.w(TAG, "Could not restore ringer mode", e)
            }
        }
        originalRingerMode = null

        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null

        _state.update { it.copy(running = false) }
    }

    /** Runs on the sensor thread. */
    override fun onSensorChanged(event: SensorEvent) {
        classifier?.onSensorEvent(event.sensor.type, event.timestamp, event.values)
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit

    /** Runs on the sensor thread. */
    private fun onClassified(c: Classification) {
        val ringer = ringerModeFor(c.label)?.let(::applyRingerMode)
        _state.update {
            it.copy(
                current = c,
                history = (listOf(c) + it.history).take(HISTORY_SIZE),
                ringer = ringer ?: it.ringer,
            )
        }
    }

    private fun applyRingerMode(mode: Int): RingerStatus {
        // Without DND access, switching into or out of silent throws. Rather than apply some modes
        // and not others, apply none and report what would have been set.
        if (!notificationManager.isNotificationPolicyAccessGranted) {
            return RingerStatus(mode, applied = false, note = "Do Not Disturb access not granted")
        }
        return try {
            val current = audioManager.ringerMode
            if (current != mode) {
                if (originalRingerMode == null) originalRingerMode = current
                audioManager.ringerMode = mode
            }
            RingerStatus(mode, applied = true)
        } catch (e: SecurityException) {
            Log.w(TAG, "setRingerMode($mode) failed", e)
            RingerStatus(mode, applied = false, note = "Not permitted on this device")
        }
    }

    private fun goForeground() {
        notificationManager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Context demo", NotificationManager.IMPORTANCE_LOW)
        )
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Context demo running")
            .setContentText("Classifying context and adjusting the ringer")
            .setContentIntent(openApp)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }
}
