package com.example.logger

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Checks that the Kotlin decisions reproduce the Python evaluation exactly, on the features of all
 * 336 recorded 5 s windows. Test vectors are written by ml/export_cascade.py.
 */
class CascadeDecisionTest {

    private data class Row(val features: FeatureVector, val expectedRules: String, val expectedCascade: String)

    private val rows: List<Row> by lazy {
        val stream = javaClass.classLoader!!.getResourceAsStream("cascade_test_vectors.csv")
            ?: error("cascade_test_vectors.csv missing: run ml/export_cascade.py")
        val lines = stream.bufferedReader().readLines().filter { it.isNotBlank() }
        val header = lines.first().split(',')
        fun col(name: String) = header.indexOf(name).also { require(it >= 0) { "missing column $name" } }
        val mean = col("accel_mag_mean")
        val astd = col("accel_mag_std")
        val gstd = col("gyro_mag_std")
        val light = col("light_lux")
        val prox = col("proximity_near")
        val rules = col("expected_rules")
        val cascade = col("expected_cascade")
        lines.drop(1).map { line ->
            val v = line.split(',')
            Row(
                FeatureVector(v[mean].toDouble(), v[astd].toDouble(), v[gstd].toDouble(),
                    v[light].toDouble(), v[prox].toDouble()),
                v[rules],
                v[cascade],
            )
        }
    }

    @Test
    fun vectorsLoaded() {
        assertEquals(336, rows.size)
    }

    @Test
    fun thresholdRulesMatchPython() {
        val mismatches = rows.count { ThresholdDecision.decide(it.features).id != it.expectedRules }
        assertEquals("windows where Kotlin rules differ from Python", 0, mismatches)
    }

    @Test
    fun cascadeMatchesPython() {
        val mismatches = rows.count { CascadeDecision.decide(it.features).id != it.expectedCascade }
        assertEquals("windows where Kotlin cascade differs from Python", 0, mismatches)
    }

    @Test
    fun cascadeKeepsRulesForPocketAndTable() {
        for (row in rows) {
            val rules = ThresholdDecision.decide(row.features)
            if (rules == ContextLabel.POCKET || rules == ContextLabel.TABLE) {
                assertEquals(rules, CascadeDecision.decide(row.features))
            }
        }
    }

    @Test
    fun cascadeFallsBackToRulesWhenLightIsMissing() {
        // Light never reported: the rules say hand_* (not dark enough for pocket), the tree is skipped.
        val f = FeatureVector(9.9, 0.2, 0.1, Double.NaN, Double.NaN)
        assertEquals(ThresholdDecision.decide(f), CascadeDecision.decide(f))
    }
}
