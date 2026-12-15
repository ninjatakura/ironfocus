package com.personal.ironfocus

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

enum class InterventionArm(val id: Int, val label: String, val shortDesc: String) {
    BREATH_GATE(0, "Breath Countdown", "Risk-scaled breathing pause"),
    ARITHMETIC_SHOCK(1, "Prefrontal Math", "Mental multiplication interrupt"),
    INTENTION_MIRROR(2, "Intention Mirror", "Type honest 25+ char reason"),
    MEMORY_RECALL(3, "Working Memory", "4s flash + recall sequence"),
    HARD_STARE_LOCK(4, "Hard Stare-Down", "Extended 45-90s high-risk lock");

    companion object {
        fun fromId(id: Int): InterventionArm = values().firstOrNull { it.id == id } ?: BREATH_GATE
    }
}

data class ContextSnapshot(
    val features: DoubleArray,
    val hourOfDay: Int,
    val isCharging: Boolean,
    val fastUnlock: Boolean,
    val switchesLast3Min: Int,
    val cravingCascade: Boolean
)

/**
 * Thread-safe Singleton 100% On-Device Online ML Engine (v3.0):
 * 1. 10-Feature Online L2-Regularized Logistic Regression (SGD) -> Predicts P(Relapse | Context)
 * 2. Discounted 3D Disjoint LinUCB Contextual Bandit (gamma = 0.97 forgetting factor +
 *    counter-habituation streak penalty) -> Adapts automatically when your brain gets used
 *    to an intervention and rotates to whatever actually breaks the trance NOW.
 */
class OnDeviceMlEngine private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val db = BrainDatabaseHelper(appContext)
    private val prefs = PrefsManager(appContext)

    companion object {
        const val DIM_LR = 10
        const val DIM_BANDIT = 3
        const val NUM_ARMS = 5
        const val ALPHA_EXPLORE = 0.25
        const val RIDGE_PRIOR = 0.5
        const val DISCOUNT_GAMMA = 0.97
        const val L2_LAMBDA = 0.01

        val FEATURE_NAMES = arrayOf(
            "Baseline Tendency",
            "Time-of-Day (Morning/Evening Cycle)",
            "Time-of-Day (Midday/Midnight Cycle)",
            "Weekend Routine",
            "Phone Charging (Bed/Desk Trap)",
            "Instant Post-Unlock Reflex (<25s)",
            "Rapid App-Switching Restlessness",
            "Daily Open-Cap Saturation",
            "Daily Screen-Budget Exhaustion",
            "Recent Relapse Momentum"
        )

        @Volatile
        private var instance: OnDeviceMlEngine? = null

        fun getInstance(context: Context): OnDeviceMlEngine {
            return instance ?: synchronized(this) {
                instance ?: OnDeviceMlEngine(context.applicationContext).also { instance = it }
            }
        }
    }

    private var weights = DoubleArray(DIM_LR) { 0.0 }
    private var sampleCount: Int = 0
    private val aInv: Array<DoubleArray> = Array(NUM_ARMS) { scaledIdentityFlat(DIM_BANDIT, 1.0 / RIDGE_PRIOR) }
    private val bVec: Array<DoubleArray> = Array(NUM_ARMS) { DoubleArray(DIM_BANDIT) { 0.0 } }
    private val armCounts: IntArray = IntArray(NUM_ARMS) { 0 }
    private val consecArmFails: IntArray = IntArray(NUM_ARMS) { 0 }

    init {
        loadFromDb()
    }

    @Synchronized
    fun getSampleCount(): Int = sampleCount

    @Synchronized
    fun getConsecutiveFails(arm: InterventionArm): Int = consecArmFails[arm.id]

    fun buildContext(
        targetPkg: String?,
        secondsSinceUnlock: Long,
        switchesLast3Min: Int,
        cravingCascade: Boolean
    ): ContextSnapshot {
        val now = LocalDateTime.now()
        val hour = now.hour
        val angle = 2.0 * PI * (hour + now.minute / 60.0) / 24.0
        val isWeekend = (now.dayOfWeek == DayOfWeek.SATURDAY || now.dayOfWeek == DayOfWeek.SUNDAY)
        val charging = isDeviceCharging()
        val fastUnlock = secondsSinceUnlock in 0..25

        val opensRatio = if (targetPkg != null) {
            (prefs.getOpensToday(targetPkg).toDouble() / prefs.getMaxOpensPerDay().coerceAtLeast(1))
                .coerceIn(0.0, 1.5)
        } else {
            0.0
        }
        val budgetRatio = (prefs.getTotalSecondsToday().toDouble() /
            (prefs.getDailyBudgetMinutes().coerceAtLeast(1) * 60.0)).coerceIn(0.0, 1.5)
        val switchNorm = (switchesLast3Min.toDouble() / 10.0).coerceIn(0.0, 1.5)
        val relapseEma = prefs.getRecentRelapseEma().coerceIn(0.0, 1.0)

        val x = doubleArrayOf(
            1.0,
            sin(angle),
            cos(angle),
            if (isWeekend) 1.0 else 0.0,
            if (charging) 1.0 else 0.0,
            if (fastUnlock) 1.0 else 0.0,
            switchNorm,
            opensRatio,
            budgetRatio,
            relapseEma
        )
        return ContextSnapshot(x, hour, charging, fastUnlock, switchesLast3Min, cravingCascade)
    }

    private fun extractBanditContext(hourOfDay: Int, predictedRisk: Double): DoubleArray {
        val isLateNight = if (hourOfDay >= 21 || hourOfDay <= 3) 1.0 else 0.0
        val centeredRisk = predictedRisk.coerceIn(0.0, 1.0) - 0.5
        return doubleArrayOf(1.0, isLateNight, centeredRisk)
    }

    @Synchronized
    fun predictRelapseRisk(snapshot: ContextSnapshot): Double {
        var z = 0.0
        for (i in 0 until DIM_LR) {
            z += weights[i] * snapshot.features[i]
        }
        var p = 1.0 / (1.0 + exp(-z.coerceIn(-15.0, 15.0)))
        if (snapshot.cravingCascade) {
            p = (p + 0.22).coerceAtMost(0.98)
        }
        return p
    }

    @Synchronized
    fun selectInterventionArm(snapshot: ContextSnapshot, predictedRisk: Double): InterventionArm {
        for (a in 0 until NUM_ARMS) {
            if (armCounts[a] == 0) {
                return InterventionArm.fromId(a)
            }
        }

        val xb = extractBanditContext(snapshot.hourOfDay, predictedRisk)
        var bestArm = 0
        var bestScore = Double.NEGATIVE_INFINITY
        for (a in 0 until NUM_ARMS) {
            val theta = matVecMul(aInv[a], bVec[a], DIM_BANDIT)
            val mean = dot(theta, xb)
            val ax = matVecMul(aInv[a], xb, DIM_BANDIT)
            val variance = max(0.0, dot(xb, ax))
            val habituationPenalty = 0.18 * consecArmFails[a].coerceAtMost(3)
            var ucb = mean + ALPHA_EXPLORE * sqrt(variance) - habituationPenalty

            if ((sampleCount >= 15 && predictedRisk >= 0.80) || snapshot.cravingCascade) {
                if (a == InterventionArm.HARD_STARE_LOCK.id || a == InterventionArm.ARITHMETIC_SHOCK.id) {
                    ucb += 0.06
                }
            }

            if (ucb > bestScore) {
                bestScore = ucb
                bestArm = a
            }
        }
        return InterventionArm.fromId(bestArm)
    }

    @Synchronized
    fun observeOutcome(
        snapshot: ContextSnapshot,
        targetName: String,
        arm: InterventionArm,
        predictedRisk: Double,
        relapsed: Boolean,
        reward: Double,
        sessionSec: Int,
        zombieTriggered: Boolean
    ) {
        val xLr = snapshot.features
        val y = if (relapsed) 1.0 else 0.0

        // 1. Online SGD update for 10D Relapse Risk Logistic Regression
        sampleCount += 1
        val lr = 0.18 / (1.0 + 0.004 * sampleCount)
        val err = predictedRisk - y
        weights[0] = (weights[0] - lr * err * xLr[0]).coerceIn(-6.0, 6.0)
        for (i in 1 until DIM_LR) {
            val grad = err * xLr[i] + L2_LAMBDA * weights[i]
            weights[i] = (weights[i] - lr * grad).coerceIn(-6.0, 6.0)
        }

        // 2. Discounted Sherman-Morrison rank-1 update for 3D LinUCB Bandit
        val aid = arm.id
        if (reward < 0.5) {
            consecArmFails[aid] = (consecArmFails[aid] + 1).coerceAtMost(5)
        } else {
            consecArmFails[aid] = 0
        }

        val xb = extractBanditContext(snapshot.hourOfDay, predictedRisk)
        val mat = aInv[aid]
        val b = bVec[aid]
        for (i in mat.indices) mat[i] /= DISCOUNT_GAMMA
        for (i in b.indices) b[i] *= DISCOUNT_GAMMA

        val v = matVecMul(mat, xb, DIM_BANDIT)
        val denom = 1.0 + dot(xb, v)
        if (denom > 1e-9) {
            for (r in 0 until DIM_BANDIT) {
                for (c in 0 until DIM_BANDIT) {
                    mat[r * DIM_BANDIT + c] -= (v[r] * v[c]) / denom
                }
            }
            for (r in 0 until DIM_BANDIT) {
                for (c in r + 1 until DIM_BANDIT) {
                    val avg = 0.5 * (mat[r * DIM_BANDIT + c] + mat[c * DIM_BANDIT + r])
                    mat[r * DIM_BANDIT + c] = avg
                    mat[c * DIM_BANDIT + r] = avg
                }
            }
            var maxDiag = 0.0
            for (d in 0 until DIM_BANDIT) {
                if (mat[d * DIM_BANDIT + d] > maxDiag) maxDiag = mat[d * DIM_BANDIT + d]
            }
            if (maxDiag > 25.0) {
                val scale = 25.0 / maxDiag
                for (i in mat.indices) mat[i] *= scale
            }
            for (i in 0 until DIM_BANDIT) {
                b[i] += reward.coerceIn(0.0, 1.0) * xb[i]
            }
        }
        armCounts[aid] += 1

        prefs.updateRecentRelapseEma(relapsed)
        saveToDb(aid)
        db.logEpisode(
            hourOfDay = snapshot.hourOfDay,
            targetName = targetName,
            armId = aid,
            predictedRisk = predictedRisk,
            relapsed = relapsed,
            reward = reward,
            sessionSec = sessionSec,
            zombieTriggered = zombieTriggered
        )
    }

    @Synchronized
    fun getTopLearnedRiskDrivers(limit: Int = 3): List<Pair<String, Double>> {
        if (sampleCount < 5) return emptyList()
        return (1 until DIM_LR)
            .map { idx -> FEATURE_NAMES[idx] to weights[idx] }
            .filter { it.second > 0.05 }
            .sortedByDescending { it.second }
            .take(limit)
    }

    fun isDeviceCharging(): Boolean {
        return try {
            val statusIntent = appContext.registerReceiver(
                null,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            )
            val plugged = statusIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
            plugged != 0
        } catch (_: Exception) {
            false
        }
    }

    private fun saveToDb(updatedArmId: Int) {
        db.saveState("lr_weights", encodeDoubleArray(weights))
        db.saveState("sample_count", sampleCount.toString())
        db.saveState("arm_counts", armCounts.joinToString(","))
        db.saveState("consec_fails", consecArmFails.joinToString(","))
        db.saveState("arm_ainv3_$updatedArmId", encodeDoubleArray(aInv[updatedArmId]))
        db.saveState("arm_b3_$updatedArmId", encodeDoubleArray(bVec[updatedArmId]))
    }

    private fun loadFromDb() {
        db.loadState("lr_weights")?.let { decodeDoubleArray(it, DIM_LR)?.copyInto(weights) }
        db.loadState("sample_count")?.toIntOrNull()?.let { sampleCount = it }
        db.loadState("arm_counts")?.split(",")?.let { parts ->
            if (parts.size == NUM_ARMS) {
                for (i in 0 until NUM_ARMS) armCounts[i] = parts[i].toIntOrNull() ?: 0
            }
        }
        db.loadState("consec_fails")?.split(",")?.let { parts ->
            if (parts.size == NUM_ARMS) {
                for (i in 0 until NUM_ARMS) consecArmFails[i] = parts[i].toIntOrNull() ?: 0
            }
        }
        for (a in 0 until NUM_ARMS) {
            db.loadState("arm_ainv3_$a")?.let { decodeDoubleArray(it, DIM_BANDIT * DIM_BANDIT)?.copyInto(aInv[a]) }
            db.loadState("arm_b3_$a")?.let { decodeDoubleArray(it, DIM_BANDIT)?.copyInto(bVec[a]) }
        }
    }

    private fun scaledIdentityFlat(n: Int, scale: Double): DoubleArray {
        val arr = DoubleArray(n * n) { 0.0 }
        for (i in 0 until n) arr[i * n + i] = scale
        return arr
    }

    private fun matVecMul(mat: DoubleArray, vec: DoubleArray, dim: Int): DoubleArray {
        val out = DoubleArray(dim)
        for (r in 0 until dim) {
            var sum = 0.0
            val offset = r * dim
            for (c in 0 until dim) sum += mat[offset + c] * vec[c]
            out[r] = sum
        }
        return out
    }

    private fun dot(a: DoubleArray, b: DoubleArray): Double {
        var s = 0.0
        for (i in a.indices) s += a[i] * b[i]
        return s
    }

    private fun encodeDoubleArray(arr: DoubleArray): String {
        return arr.joinToString(",") { String.format(Locale.US, "%.6f", it) }
    }

    private fun decodeDoubleArray(raw: String, expectedLen: Int): DoubleArray? {
        val parts = raw.split(",")
        if (parts.size != expectedLen) return null
        val out = DoubleArray(expectedLen)
        for (i in 0 until expectedLen) out[i] = parts[i].toDoubleOrNull() ?: return null
        return out
    }
}
