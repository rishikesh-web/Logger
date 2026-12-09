package com.example.logger

import android.hardware.Sensor
import android.os.Handler
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.sqrt

/*
 * ================================================================================================
 * FEATURE EXTRACTION SPEC, v2. Any offline (Python) reimplementation must follow this exactly.
 * v2: window lengthened from 2 s to 5 s to match the 5 s windows the models were trained on
 * (data/windows_5s.csv). Classification still runs every 2 s, so consecutive windows overlap.
 * ================================================================================================
 *
 * Input samples
 *   Raw SensorEvents from TYPE_ACCELEROMETER, TYPE_GYROSCOPE, TYPE_LIGHT, TYPE_PROXIMITY.
 *   t = SensorEvent.timestamp in nanoseconds (SystemClock.elapsedRealtimeNanos() time base). This is
 *   the same value as the logger CSV's event_timestamp_ns column. Values are float32; in Python,
 *   parse the CSV value columns as np.float32 and cast to np.float64 before any arithmetic.
 *
 * Classification times
 *   One feature vector every 2 s (CLASSIFY_INTERVAL_MS). On device, t_end is
 *   SystemClock.elapsedRealtimeNanos() at the moment of the tick. Offline, t_end may be any grid,
 *   e.g. t_end_k = t_first + k * 2_000_000_000.
 *
 * Window
 *   W = 5_000_000_000 ns (WINDOW_NS). A motion sample is in the window iff
 *       t_end - W < t <= t_end          (open on the left, closed on the right)
 *   On device, only samples already delivered at tick time can be included. Sensors are registered
 *   without batching, so in practice this excludes at most the last ~1 sample per sensor.
 *   The first classification runs W after start, so every window is full.
 *
 * Magnitude of a 3-axis sample
 *   m = sqrt(x^2 + y^2 + z^2), computed in float64.
 *
 * Feature vector, in this fixed order (index  name  [unit]  definition):
 *   0  accel_mag_mean  [m/s^2]  mean of m over accelerometer window samples = sum(m) / N.
 *                               Includes gravity (about 9.81 at rest).
 *   1  accel_mag_std   [m/s^2]  population std of the same m: sqrt(sum((m - mean)^2) / N).
 *                               Divides by N, not N - 1 (numpy np.std default, ddof=0).
 *   2  gyro_mag_std    [rad/s]  population std (as above) of m over gyroscope window samples.
 *   3  light_lux       [lux]    x of the most recent light sample with t <= t_end. Not limited to
 *                               the window: light is an on-change sensor, so this is a forward fill.
 *   4  proximity_near  [0 or 1] 1.0 if x of the most recent proximity sample with t <= t_end
 *                               (forward fill, as above) is < Sensor.maximumRange, else 0.0. The
 *                               comparison is done in float32. maximumRange is device-specific; it
 *                               is shown on the demo screen and logged to logcat when the demo
 *                               starts.
 *                               Device caveat: on the Galaxy S22 the public proximity sensor is
 *                               a touch-based stand-in that only reports with the screen on, so
 *                               this feature is effectively always 0 there with the screen off.
 *                               Keep it in the vector (fixed order) but don't rely on it.
 *
 * Missing data
 *   Features 0 and 1 are NaN if the window has no accelerometer samples; feature 2 is NaN if it has
 *   no gyroscope samples. With N = 1 the std is 0.0. Features 3 and 4 are NaN if no sample of that
 *   sensor has been seen yet (or the sensor does not exist).
 *
 * Summation is sequential in timestamp order. np.mean / np.std use pairwise summation, so results
 * agree with this code up to floating-point rounding (relative error around 1e-15), not bit for bit.
 * ================================================================================================
 */

const val WINDOW_NS = 5_000_000_000L
const val CLASSIFY_INTERVAL_MS = 2_000L

enum class ContextLabel(val id: String) {
    POCKET("pocket"),
    TABLE("table"),
    HAND_ACTIVE("hand_active"),
    HAND_IDLE("hand_idle"),
    UNKNOWN("unknown"),
}

/** Field order matches the spec above and [toDoubleArray]. */
data class FeatureVector(
    val accelMagMean: Double,
    val accelMagStd: Double,
    val gyroMagStd: Double,
    val lightLux: Double,
    val proximityNear: Double,
) {
    fun toDoubleArray() = doubleArrayOf(accelMagMean, accelMagStd, gyroMagStd, lightLux, proximityNear)

    companion object {
        val NAMES = listOf("accel_mag_mean", "accel_mag_std", "gyro_mag_std", "light_lux", "proximity_near")
    }
}

/** One raw sensor sample; [t] is SensorEvent.timestamp in ns. Single-value sensors use only [x]. */
class Sample(val t: Long, val x: Float, val y: Float, val z: Float)

data class Classification(val wallTimeMs: Long, val label: ContextLabel, val features: FeatureVector)

/**
 * Pure feature extraction, exactly as specified above.
 *
 * [accel] and [gyro] may contain samples outside the window; they are filtered here. [light] and
 * [proximity] must be the most recent sample of that sensor with t <= [tEndNs], or null.
 */
fun extractFeatures(
    accel: Iterable<Sample>,
    gyro: Iterable<Sample>,
    light: Sample?,
    proximity: Sample?,
    proximityMaxRange: Float,
    tEndNs: Long,
): FeatureVector {
    val windowStart = tEndNs - WINDOW_NS
    fun magnitudes(samples: Iterable<Sample>) =
        samples.filter { it.t > windowStart && it.t <= tEndNs }.map(::magnitude)

    val a = magnitudes(accel)
    val g = magnitudes(gyro)
    val aMean = mean(a)
    return FeatureVector(
        accelMagMean = aMean,
        accelMagStd = populationStd(a, aMean),
        gyroMagStd = populationStd(g, mean(g)),
        lightLux = light?.x?.toDouble() ?: Double.NaN,
        proximityNear = proximity?.let { if (it.x < proximityMaxRange) 1.0 else 0.0 } ?: Double.NaN,
    )
}

private fun magnitude(s: Sample): Double {
    val x = s.x.toDouble()
    val y = s.y.toDouble()
    val z = s.z.toDouble()
    return sqrt(x * x + y * y + z * z)
}

private fun mean(values: List<Double>): Double {
    if (values.isEmpty()) return Double.NaN
    var sum = 0.0
    for (v in values) sum += v
    return sum / values.size
}

private fun populationStd(values: List<Double>, mean: Double): Double {
    if (values.isEmpty()) return Double.NaN
    var sumSq = 0.0
    for (v in values) sumSq += (v - mean) * (v - mean)
    return sqrt(sumSq / values.size)
}

/** The swappable decision step: features in, label out. A trained model implements this. */
fun interface ContextDecision {
    fun decide(features: FeatureVector): ContextLabel
}

/** Hand-written thresholds. Used alone, or as the first stage of [CascadeDecision]. */
object ThresholdDecision : ContextDecision {
    private const val DARK_LUX = 10.0
    // Pocket by light alone. Needed because some phones' public proximity sensor never reports
    // "near" with the screen off (Galaxy S22: the public sensor is a touch-based "Palm Proximity"
    // stand-in; the real IR sensor is restricted to Samsung apps). Participant 1 pocket data: 0 lux;
    // every other label averaged 12+ lux.
    private const val POCKET_LUX = 2.0
    private const val STILL_ACCEL_STD = 0.03 // m/s^2; a phone on a table is nearly motionless
    private const val STILL_GYRO_STD = 0.01 // rad/s
    private const val ACTIVE_ACCEL_STD = 0.5 // m/s^2
    private const val ACTIVE_GYRO_STD = 0.3 // rad/s

    override fun decide(features: FeatureVector): ContextLabel {
        val f = features
        if (f.accelMagMean.isNaN()) return ContextLabel.UNKNOWN
        val dark = f.lightLux.isNaN() || f.lightLux < DARK_LUX
        val gyroStd = if (f.gyroMagStd.isNaN()) 0.0 else f.gyroMagStd
        return when {
            f.proximityNear == 1.0 && dark -> ContextLabel.POCKET
            f.lightLux < POCKET_LUX -> ContextLabel.POCKET
            f.accelMagStd < STILL_ACCEL_STD && gyroStd < STILL_GYRO_STD -> ContextLabel.TABLE
            f.accelMagStd > ACTIVE_ACCEL_STD || gyroStd > ACTIVE_GYRO_STD -> ContextLabel.HAND_ACTIVE
            else -> ContextLabel.HAND_IDLE
        }
    }
}

/**
 * Rules decide where the phone is; a learned tree decides how a hand-held phone is being used.
 *
 * [ThresholdDecision] runs first. pocket / table / unknown answers are kept. When the rules say
 * hand_active or hand_idle, [HandActivityTree] (generated by ml/export_cascade.py) decides which.
 *
 * Evaluation (ml/eval_hybrid.py, report/hybrid/): about 0.88 accuracy on recorded conditions vs
 * 0.70 for the rules alone, but about 0.65 vs 0.70 on unseen recording sessions. Caveat: the tree
 * relies partly on light (bright -> hand_active) because the recorded hand_active session was in a
 * brighter room than hand_idle, so its hand decision depends on room brightness.
 */
object CascadeDecision : ContextDecision {
    override fun decide(features: FeatureVector): ContextLabel {
        val where = ThresholdDecision.decide(features)
        if (where != ContextLabel.HAND_ACTIVE && where != ContextLabel.HAND_IDLE) return where
        val f = features
        // The tree was trained on complete windows; fall back to the rules if an input is missing.
        if (f.accelMagStd.isNaN() || f.gyroMagStd.isNaN() || f.lightLux.isNaN()) return where
        return HandActivityTree.decide(f.accelMagStd, f.gyroMagStd, f.lightLux)
    }
}

/**
 * Keeps a rolling buffer of recent samples and classifies every [CLASSIFY_INTERVAL_MS].
 *
 * Not thread-safe: [onSensorEvent], [start] and the periodic classification must all run on the
 * thread of the [Handler] passed to [start].
 */
class ContextClassifier(
    private val proximityMaxRange: Float,
    private val decision: ContextDecision = CascadeDecision,
) {
    private val accel = ArrayDeque<Sample>()
    private val gyro = ArrayDeque<Sample>()
    private var lastLight: Sample? = null
    private var lastProximity: Sample? = null

    private val _label = MutableStateFlow(ContextLabel.UNKNOWN)
    val label: StateFlow<ContextLabel> get() = _label

    private val _features = MutableStateFlow<FeatureVector?>(null)
    val features: StateFlow<FeatureVector?> get() = _features

    /** Called on the handler thread after each classification. */
    var onClassified: ((Classification) -> Unit)? = null

    @Volatile private var handler: Handler? = null
    private val tick = object : Runnable {
        override fun run() {
            classify(SystemClock.elapsedRealtimeNanos())
            handler?.postDelayed(this, CLASSIFY_INTERVAL_MS)
        }
    }

    fun start(handler: Handler) {
        this.handler = handler
        handler.postDelayed(tick, WINDOW_NS / 1_000_000) // first window full, then every interval
    }

    fun stop() {
        handler?.removeCallbacks(tick)
        handler = null
    }

    fun onSensorEvent(type: Int, timestampNs: Long, values: FloatArray) {
        when (type) {
            Sensor.TYPE_ACCELEROMETER -> accel.addLast(Sample(timestampNs, values[0], values[1], values[2]))
            Sensor.TYPE_GYROSCOPE -> gyro.addLast(Sample(timestampNs, values[0], values[1], values[2]))
            Sensor.TYPE_LIGHT -> lastLight = Sample(timestampNs, values[0], 0f, 0f)
            Sensor.TYPE_PROXIMITY -> lastProximity = Sample(timestampNs, values[0], 0f, 0f)
        }
    }

    fun classify(tEndNs: Long): Classification {
        val windowStart = tEndNs - WINDOW_NS
        while (accel.isNotEmpty() && accel.first().t <= windowStart) accel.removeFirst()
        while (gyro.isNotEmpty() && gyro.first().t <= windowStart) gyro.removeFirst()

        val f = extractFeatures(accel, gyro, lastLight, lastProximity, proximityMaxRange, tEndNs)
        val result = Classification(System.currentTimeMillis(), decision.decide(f), f)
        _features.value = f
        _label.value = result.label
        onClassified?.invoke(result)
        return result
    }
}
