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
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground service that writes raw sensor samples to a CSV file.
 *
 * A foreground service keeps the process from being treated as idle (Android 9+ stops delivering
 * sensor events to idle apps), and a partial wake lock keeps the CPU awake while the screen is
 * off so that events are not dropped when the device would otherwise suspend.
 *
 * Each session is timed (see [SESSION_MS]): the first [WARMUP_NS] are discarded while the phone is
 * being put in position, then [SAMPLE_COUNT] consecutive [SAMPLE_NS] windows are recorded, each row
 * tagged with its 1-based sample_id, then the last 5 s are discarded and the session stops itself.
 * Window membership uses the hardware timestamp (event.timestamp), not the write time.
 *
 * All file writes happen on a dedicated sensor thread; the writer is opened before the thread
 * starts and closed only after the thread has been joined, so no lock is needed.
 */
class SensorLoggingService : Service(), SensorEventListener {

    data class Status(
        val recording: Boolean = false,
        val fileName: String? = null,
        val error: String? = null,
        /** SystemClock.elapsedRealtime() when the session started, for the UI countdown. */
        val sessionStartElapsedMs: Long = 0,
        /** True once a session has run its full length; false if stopped early. */
        val completed: Boolean = false,
    )

    companion object {
        private const val TAG = "SensorLogger"
        private const val EXTRA_PARTICIPANT = "participant"
        private const val EXTRA_LABEL = "label"
        private const val CHANNEL_ID = "recording"
        private const val NOTIFICATION_ID = 1

        const val WARMUP_NS = 5_000_000_000L
        const val SAMPLE_NS = 15_000_000_000L
        const val SAMPLE_COUNT = 8
        const val RECORD_END_NS = WARMUP_NS + SAMPLE_COUNT * SAMPLE_NS // 125 s
        // 5 s warm-up + 120 s recorded + 5 s discarded at the end = 2:10
        const val SESSION_MS = RECORD_END_NS / 1_000_000 + 5_000L

        /** Sensor types to log, mapped to the name written in the sensor_type column. */
        val SENSORS = linkedMapOf(
            Sensor.TYPE_ACCELEROMETER to "accelerometer",
            Sensor.TYPE_GYROSCOPE to "gyroscope",
            Sensor.TYPE_PROXIMITY to "proximity",
            Sensor.TYPE_LIGHT to "light",
        )

        private val _status = MutableStateFlow(Status())
        val status: StateFlow<Status> get() = _status

        /** Rows written in the current (or most recent) session. */
        val samplesWritten = AtomicLong(0)

        fun start(context: Context, participantId: String, label: String) {
            val intent = Intent(context, SensorLoggingService::class.java)
                .putExtra(EXTRA_PARTICIPANT, participantId)
                .putExtra(EXTRA_LABEL, label)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SensorLoggingService::class.java))
        }
    }

    private lateinit var sensorManager: SensorManager
    private var sensorThread: HandlerThread? = null
    private var writer: BufferedWriter? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var file: File? = null
    /** elapsedRealtimeNanos() at session start; event.timestamp uses the same time base. */
    private var sessionStartNs = 0L
    private var completed = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val autoStop = Runnable {
        completed = true
        stopSelf()
    }

    // Sensor thread only. Light and proximity only report on change, so the last reading seen
    // during warm-up is written at the start of sample 1; otherwise a sensor that doesn't change
    // during the session would have no rows at all.
    private var recordingStarted = false
    private val lastWarmupEvent = HashMap<Int, Pair<Long, Float>>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForegroundService() requires startForeground() to be called promptly in all cases.
        goForeground()
        if (writer != null) return START_NOT_STICKY // already recording

        val participantId = intent?.getStringExtra(EXTRA_PARTICIPANT)
        val label = intent?.getStringExtra(EXTRA_LABEL)
        if (participantId.isNullOrEmpty() || label.isNullOrEmpty()) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startRecording(participantId, label)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start recording", e)
            stopRecording()
            _status.value = Status(error = "Failed to start: ${e.message}")
            stopSelf()
        }
        // Don't let the system restart us with a null intent; a resumed session would be mislabeled.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopRecording()
        super.onDestroy()
    }

    @SuppressLint("WakelockTimeout") // Released in stopRecording(), which onDestroy() always calls.
    private fun startRecording(participantId: String, label: String) {
        val sensors = SENSORS.keys.mapNotNull { type ->
            sensorManager.getDefaultSensor(type).also {
                if (it == null) Log.w(TAG, "Sensor unavailable: ${SENSORS[type]}")
            }
        }
        // The other sensors are optional, but without motion data the recording is useless.
        check(sensors.any { it.type == Sensor.TYPE_ACCELEROMETER }) { "No accelerometer on this device" }

        val dir = getExternalFilesDir(null) ?: throw IOException("External storage unavailable")
        val file = File(dir, "${label}_data_${participantId}_${System.currentTimeMillis() / 1000}.csv")
        this.file = file
        writer = BufferedWriter(FileWriter(file), 64 * 1024).apply {
            write("timestamp_ms,event_timestamp_ns,sample_id,sensor_type,x,y,z\n")
        }
        samplesWritten.set(0)
        completed = false
        sessionStartNs = SystemClock.elapsedRealtimeNanos()
        recordingStarted = false
        lastWarmupEvent.clear()

        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Logger:recording")
            .apply { acquire() }

        // Thread.start() happens-after the writer assignment above, so the sensor thread sees it.
        val thread = HandlerThread("SensorLogger").apply { start() }
        sensorThread = thread
        val handler = Handler(thread.looper)
        for (sensor in sensors) {
            if (!sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME, handler)) {
                Log.w(TAG, "Failed to register listener for ${SENSORS[sensor.type]}")
            }
        }

        mainHandler.postDelayed(autoStop, SESSION_MS)

        Log.i(TAG, "Recording to ${file.absolutePath}")
        _status.value = Status(
            recording = true,
            fileName = file.name,
            sessionStartElapsedMs = sessionStartNs / 1_000_000,
        )
    }

    private fun stopRecording() {
        mainHandler.removeCallbacks(autoStop)
        sensorManager.unregisterListener(this)
        // Let any in-flight callback finish, then make sure no more writes can happen.
        sensorThread?.let {
            it.quitSafely()
            it.join()
        }
        sensorThread = null

        writer?.let {
            try {
                it.flush()
                it.close()
            } catch (e: IOException) {
                Log.e(TAG, "Failed to close CSV", e)
                _status.value = _status.value.copy(error = "Failed to close file: ${e.message}")
            }
            Log.i(TAG, "Stopped after ${samplesWritten.get()} samples")
        }
        val hadSession = writer != null
        writer = null

        // Make partial sessions impossible to mistake for full ones.
        var fileName = file?.name
        file?.let { f ->
            if (hadSession && !completed) {
                val renamed = File(f.parentFile, f.nameWithoutExtension + "_incomplete.csv")
                if (f.renameTo(renamed)) fileName = renamed.name
            }
        }
        file = null
        if (hadSession && completed) vibrateDone()

        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null

        _status.value = _status.value.copy(recording = false, fileName = fileName, completed = completed)
    }

    /** Two short pulses so the session end can be felt with the phone in a pocket. */
    private fun vibrateDone() {
        getSystemService(Vibrator::class.java)?.vibrate(
            VibrationEffect.createWaveform(longArrayOf(0, 300, 200, 300), -1)
        )
    }

    /** Runs on the sensor thread. */
    override fun onSensorChanged(event: SensorEvent) {
        val w = writer ?: return
        val type = event.sensor.type
        if (type !in SENSORS) return
        val rel = event.timestamp - sessionStartNs
        if (rel < WARMUP_NS) {
            if (type == Sensor.TYPE_LIGHT || type == Sensor.TYPE_PROXIMITY) {
                lastWarmupEvent[type] = event.timestamp to event.values[0]
            }
            return
        }
        if (rel >= RECORD_END_NS) return
        val sampleId = (rel - WARMUP_NS) / SAMPLE_NS + 1
        try {
            if (!recordingStarted) {
                recordingStarted = true
                for ((sensorType, last) in lastWarmupEvent) {
                    writeRow(w, sensorType, last.first, 1, floatArrayOf(last.second))
                }
            }
            writeRow(w, type, event.timestamp, sampleId, event.values)
        } catch (e: IOException) {
            Log.e(TAG, "Write failed", e)
            sensorManager.unregisterListener(this)
            mainHandler.post {
                _status.value = _status.value.copy(error = "Write failed: ${e.message}")
                stopSelf()
            }
        }
    }

    /**
     * timestamp_ms: wall clock at write time, for aligning sessions.
     * event_timestamp_ns: hardware sample time (SystemClock.elapsedRealtimeNanos() base), for
     * accurate sampling intervals.
     */
    private fun writeRow(w: BufferedWriter, type: Int, timestampNs: Long, sampleId: Long, v: FloatArray) {
        w.append(System.currentTimeMillis().toString()).append(',')
            .append(timestampNs.toString()).append(',')
            .append(sampleId.toString()).append(',')
            .append(SENSORS.getValue(type)).append(',')
            .append(v[0].toString())
        if (type == Sensor.TYPE_ACCELEROMETER || type == Sensor.TYPE_GYROSCOPE) {
            w.append(',').append(v[1].toString()).append(',').append(v[2].toString())
        } else {
            w.append(",,")
        }
        w.append('\n')
        samplesWritten.incrementAndGet()
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit

    private fun goForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Recording", NotificationManager.IMPORTANCE_LOW)
        )
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Recording sensor data")
            .setContentText("Tap to open Logger")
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
