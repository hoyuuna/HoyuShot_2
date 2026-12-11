package app.hoyu.shot.camera.analyzer

import android.content.Context
import app.hoyu.shot.model.HistogramData
import kotlin.math.abs
import kotlin.math.ln

/**
 * Online Recursive Least Squares (RLS) learner that observes what target luminance the device's
 * native hardware AE settles on across different scenes (in Auto/Program mode) and predicts
 * that target luminance for software-metered modes (Shutter Priority / ISO Priority).
 */
class AutoAeLearner(context: Context) {

    companion object {
        private const val PREFS_NAME = "hoyu_auto_ae_learner"
        private const val KEY_WEIGHTS = "weights_v1"
        private const val KEY_COV = "cov_v1"
        private const val KEY_SAMPLES = "samples_v1"

        private const val DIM = 5
        private const val FORGETTING_FACTOR = 0.995
        private const val PRIOR_BASE_LUMA = 118.0
        private const val MIN_SAMPLE_INTERVAL_MS = 550L
        private const val FORCE_SAMPLE_INTERVAL_MS = 4500L
        private const val SAVE_INTERVAL_MS = 5000L
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // Feature weights: [bias, sceneLogEv, highlightClipRatio, shadowRatio, contrastSkew]
    private val weights = DoubleArray(DIM)
    // Inverse covariance matrix P (DIM x DIM, row-major)
    private val pMatrix = DoubleArray(DIM * DIM)

    @Volatile
    var sampleCount: Int = 0
        private set

    private var lastSampleMs = 0L
    private var lastSaveMs = 0L
    private var lastFeatures: DoubleArray? = null

    init {
        loadState()
    }

    private fun resetToPrior() {
        weights[0] = PRIOR_BASE_LUMA
        weights[1] = 0.0
        weights[2] = -35.0
        weights[3] = 10.0
        weights[4] = 0.0

        pMatrix.fill(0.0)
        // Allow bias to adapt faster, feature slopes to adapt smoothly with regularization
        pMatrix[0 * DIM + 0] = 40.0
        pMatrix[1 * DIM + 1] = 15.0
        pMatrix[2 * DIM + 2] = 60.0
        pMatrix[3 * DIM + 3] = 30.0
        pMatrix[4 * DIM + 4] = 20.0
        sampleCount = 0
    }

    private fun loadState() {
        val wStr = prefs.getString(KEY_WEIGHTS, null)
        val pStr = prefs.getString(KEY_COV, null)
        val count = prefs.getInt(KEY_SAMPLES, 0)
        if (wStr != null && pStr != null && count > 0) {
            val wParts = wStr.split(",")
            val pParts = pStr.split(",")
            if (wParts.size == DIM && pParts.size == DIM * DIM) {
                try {
                    for (i in 0 until DIM) weights[i] = wParts[i].toDouble()
                    for (i in 0 until DIM * DIM) pMatrix[i] = pParts[i].toDouble()
                    sampleCount = count
                    return
                } catch (_: NumberFormatException) {
                    // Fall back to prior if corrupted
                }
            }
        }
        resetToPrior()
    }

    @Synchronized
    fun persist() {
        prefs.edit()
            .putString(KEY_WEIGHTS, weights.joinToString(","))
            .putString(KEY_COV, pMatrix.joinToString(","))
            .putInt(KEY_SAMPLES, sampleCount)
            .apply()
        lastSaveMs = System.currentTimeMillis()
    }

    private fun extractFeatures(hist: HistogramData, iso: Int, shutterNanos: Long): DoubleArray {
        val expProduct = (iso.coerceAtLeast(25).toDouble() * shutterNanos.coerceAtLeast(10_000L).toDouble())
        // Reference: ISO 100 * 1/100s = 1e9 ns -> log2 = 0. Night ~ +6 stops, bright sun ~ -6 stops.
        val logEv = (ln(expProduct / 1_000_000_000.0) / ln(2.0)).coerceIn(-8.0, 8.0) / 4.0
        val skew = ((hist.weightedMeanLuma - hist.medianLuma) / 64.0).coerceIn(-1.0, 1.0)
        return doubleArrayOf(
            1.0,
            logEv,
            hist.highlightClipRatio.coerceIn(0.0, 1.0),
            hist.shadowRatio.coerceIn(0.0, 1.0),
            skew
        )
    }

    /**
     * Records a settled hardware-AE frame in Auto/Program mode (EV=0, no flash)
     * and updates the RLS weights online.
     */
    @Synchronized
    fun observe(hist: HistogramData, iso: Int, shutterNanos: Long) {
        val now = System.currentTimeMillis()
        if (now - lastSampleMs < MIN_SAMPLE_INTERVAL_MS) return

        val observedLuma = (0.65 * hist.weightedMeanLuma + 0.35 * hist.medianLuma).coerceIn(15.0, 235.0)
        // Skip extreme sensor-saturated or pitch-black frames where AE has already hit hardware limits
        if (observedLuma < 25.0 || observedLuma > 220.0) return

        val x = extractFeatures(hist, iso, shutterNanos)

        // Anti-overfitting diversity guard: don't spam updates on an identical static scene
        val prev = lastFeatures
        if (prev != null && now - lastSampleMs < FORCE_SAMPLE_INTERVAL_MS) {
            val changed = abs(x[1] - prev[1]) > 0.06 ||
                abs(x[2] - prev[2]) > 0.025 ||
                abs(x[3] - prev[3]) > 0.04 ||
                abs(x[4] - prev[4]) > 0.06
            if (!changed) return
        }

        lastSampleMs = now
        lastFeatures = x

        // RLS update:
        // Px = P * x
        val px = DoubleArray(DIM)
        for (i in 0 until DIM) {
            var sum = 0.0
            for (j in 0 until DIM) {
                sum += pMatrix[i * DIM + j] * x[j]
            }
            px[i] = sum
        }

        // denom = lambda + x^T * P * x
        var xPx = 0.0
        for (i in 0 until DIM) xPx += x[i] * px[i]
        val denom = FORGETTING_FACTOR + xPx
        if (denom <= 1e-9) return

        // k = Px / denom
        val k = DoubleArray(DIM) { i -> px[i] / denom }

        // Prediction error (clamped so a single outlier frame can't destabilize weights)
        var yHat = 0.0
        for (i in 0 until DIM) yHat += weights[i] * x[i]
        val err = (observedLuma - yHat).coerceIn(-35.0, 35.0)

        for (i in 0 until DIM) {
            weights[i] += k[i] * err
        }
        // Keep base bias within sensible photographic middle-gray range
        weights[0] = weights[0].coerceIn(75.0, 165.0)

        // P = (P - k * (Px)^T) / lambda
        val invLambda = 1.0 / FORGETTING_FACTOR
        for (i in 0 until DIM) {
            val ki = k[i]
            for (j in 0 until DIM) {
                pMatrix[i * DIM + j] = (pMatrix[i * DIM + j] - ki * px[j]) * invLambda
            }
        }

        sampleCount++
        if (now - lastSaveMs >= SAVE_INTERVAL_MS) {
            persist()
        }
    }

    /**
     * Predicts the base target luminance (before EV compensation) for the given scene,
     * smoothly blending from the default heuristic prior as samples accumulate.
     */
    @Synchronized
    fun predictBaseTargetLuma(hist: HistogramData, iso: Int, shutterNanos: Long, priorTarget: Double): Double {
        if (sampleCount <= 0) return priorTarget
        val x = extractFeatures(hist, iso, shutterNanos)
        var pred = 0.0
        for (i in 0 until DIM) pred += weights[i] * x[i]
        val safePred = pred.coerceIn(60.0, 175.0)
        // Ramp trust from 0% -> 90% over the first 16 diverse Auto samples
        val alpha = (sampleCount / 16.0).coerceIn(0.0, 0.90)
        return (1.0 - alpha) * priorTarget + alpha * safePred
    }
}
