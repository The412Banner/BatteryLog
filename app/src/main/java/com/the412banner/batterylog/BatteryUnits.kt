package com.the412banner.batterylog

import android.content.Context
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

/**
 * What a raw [android.os.BatteryManager] value means.
 *
 * Android defines current in µA and the charge counter in µAh, but manufacturers are not consistent and —
 * crucially — **the two properties do not always use the same scale on the same phone**. The old code
 * derived one flag from the charge counter and applied it to the current, which is wrong in both directions:
 *
 *  - POCO / MIUI: charge counter in mAh (so the old heuristic says "milli") but CURRENT_NOW in µA.
 *    The current was multiplied by 1000 → 750 000 mA and thousands of watts.
 *  - Realme (and similar): charge counter in µAh (so the old heuristic says "micro") but CURRENT_NOW in mA.
 *    The current was taken as-is → 2 mA and ~0.001 W.
 *
 * So the counter and the current are now scaled independently: [isMilli] keeps applying to the charge
 * counter only, and [UnitResolver] decides the current from the data itself.
 */

/** Which scale a raw CURRENT_NOW value uses. */
enum class CurrentScale(val label: String) {
    Micro("µA"),
    Milli("mA"),
}

/** Where the current [CurrentScale] came from. Printed in the sensor report so a bad phone is diagnosable. */
enum class ScaleSource(val label: String) {
    Override("set in Settings"),
    Energy("energy counter"),
    CapacityRate("battery level rate"),
    Learned("learned on this device"),
    Default("default (µA)"),
}

/** The scale and the current sign correction that apply to this device. */
data class UnitDecision(
    val scale: CurrentScale = CurrentScale.Micro,
    val source: ScaleSource = ScaleSource.Default,
    val signFlipped: Boolean = false,
    /** Bumped whenever [scale] changes, so a running logger can start a fresh file instead of mixing scales. */
    val generation: Int = 0,
)

object BatteryUnits {

    /** Above anything a phone, tablet or handheld draws. Used to reject nonsense, never to accept a value. */
    const val MAX_CURRENT_UA = 20_000_000            // 20 A
    const val MAX_CURRENT_MA = MAX_CURRENT_UA / 1000.0
    /** 1S phones charge to ~4.5 V; a 2S handheld pack (Pocket FIT) to ~8.7 V. */
    const val MIN_VOLTAGE_MV = 1_500
    const val MAX_VOLTAGE_MV = 9_000
    /** No consumer device this app runs on charges or drains faster than this. */
    const val MAX_WATTS = 150.0

    // ---- charge counter (unchanged behaviour) ----

    /**
     * Android defines the charge counter in µAh, but some phones (Honor, for example) report mAh: a counter
     * that works out to a full battery under 100 mAh can only be mAh. This applies to the **counter only** —
     * use [UnitResolver] for the current, because the two can disagree.
     */
    fun isMilli(chargeCounter: Int, capacityPct: Int): Boolean =
        chargeCounter > 0 && capacityPct in 1..100 && chargeCounter.toLong() * 100 / capacityPct < 100_000

    /** Current in µA whatever the device reports. Only for callers that already know the scale. */
    fun currentUa(raw: Int, milli: Boolean): Int =
        if (milli && raw != Int.MIN_VALUE) (raw.toLong() * 1000).coerceIn(Int.MIN_VALUE + 1L, Int.MAX_VALUE.toLong()).toInt() else raw

    /** Charge counter in µAh whatever the device reports. */
    fun chargeUah(raw: Int, milli: Boolean): Int =
        if (milli && raw > 0) (raw.toLong() * 1000).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else raw

    // ---- plausibility: never show a value the hardware cannot produce ----

    fun plausibleCurrentMa(ma: Double): Boolean = !ma.isNaN() && abs(ma) <= MAX_CURRENT_MA

    fun plausibleCurrentUa(ua: Int): Boolean = ua != 0 && abs(ua.toLong()) <= MAX_CURRENT_UA

    fun plausibleVoltageMv(mv: Int): Boolean = mv in MIN_VOLTAGE_MV..MAX_VOLTAGE_MV

    fun plausibleWatts(w: Double): Boolean = !w.isNaN() && abs(w) <= MAX_WATTS

    /** Watts from a voltage and a current already in µA; NaN when the reading is impossible. */
    fun watts(mv: Int, ua: Int): Float {
        if (mv <= 0 || ua == 0) return Float.NaN
        val w = mv.toDouble() * ua.toDouble() / 1e9
        return if (plausibleWatts(w)) w.toFloat() else Float.NaN
    }
}

/**
 * Decides the current scale (and the current sign) from the data itself, with no assumption that the
 * charge counter uses the same scale. Two independent physical anchors, both taken from two consecutive
 * samples that sit in the same charging state:
 *
 *  1. **Energy counter** (`BATTERY_PROPERTY_ENERGY_COUNTER`, nWh): the energy used between the samples is a
 *     real power in watts. Compare it with V × I for each candidate scale and keep the one that matches.
 *  2. **Battery level rate**: the level drop × an assumed pack size gives an absolute current in mA.
 *     Coarse, but a 1000× error is impossible to confuse.
 *
 * A verdict is only taken when one candidate is within 3× and the other is at least 10× away, and it is
 * only committed after it repeats three times, so a noisy sample cannot flip the whole app. When neither
 * anchor is usable nothing is learned and the default (µA, the Android spec) stays in place.
 */
class CurrentUnitDetector(
    private val assumedMah: Int = 5_000,
) {
    /** One raw reading, straight from BatteryManager, before any scaling. */
    data class Reading(
        val time: Long,
        val rawCurrent: Int,
        val averageRawCurrent: Int = 0,
        val energyNwh: Long = 0,
        val voltageMv: Int = -1,
        val capacityPct: Int = -1,
        val chargeCounter: Int = 0,
        val charging: Boolean = false,
        val plugged: Int = -1,
        val status: Int = -1,
    )

    var decided: CurrentScale? = null
        private set
    var source: ScaleSource = ScaleSource.Default
        private set

    private var prev: Reading? = null
    /** A second anchor that advances only every 60 s, so the level-rate check still works at a 2 s cadence. */
    private var slowPrev: Reading? = null
    private var pendingScale: CurrentScale? = null
    private var votes = 0

    /** Consecutive agreeing verdicts needed before the decision changes. */
    private val needed = 3

    fun seed(scale: CurrentScale, from: ScaleSource) {
        decided = scale
        source = from
        pendingScale = null
        votes = 0
    }

    /** Feeds one reading; returns true when the committed decision changed. */
    fun observe(r: Reading): Boolean {
        val p = prev
        if (p == null) {
            prev = r
            slowPrev = r
            return false
        }
        // Reading the battery 1 s apart (HUD) is too noisy to measure anything; skip those.
        if (r.time - p.time < 2_000) return false
        prev = r

        val slow = slowPrev
        val slowReady = slow != null && r.time - slow.time >= 60_000
        if (slowReady) slowPrev = r

        val verdict = fromEnergy(p, r) ?: (if (slowReady) fromCapacity(slow!!, r) else null) ?: return false
        val (scale, why) = verdict
        if (!record(scale)) return false
        decided = scale
        source = why
        pendingScale = null
        votes = 0
        return true
    }

    private fun record(vote: CurrentScale): Boolean {
        if (vote == decided) {
            pendingScale = null
            votes = 0
            return false
        }
        if (vote == pendingScale) votes++ else {
            pendingScale = vote
            votes = 1
        }
        return votes >= needed
    }

    /** Energy used between two samples, in watts, compared with V × I at each candidate scale. */
    private fun fromEnergy(p: Reading, r: Reading): Pair<CurrentScale, ScaleSource>? {
        val dt = r.time - p.time
        if (dt !in 2_000..300_000) return null
        if (!sameState(p, r)) return null
        if (p.energyNwh <= 0 || r.energyNwh <= 0) return null
        val energy = abs(r.energyNwh - p.energyNwh)
        // Too small to measure, or a counter reset rather than a real change.
        if (energy < 1_000 || energy > 5_000_000_000L) return null
        if (r.rawCurrent == 0 || !BatteryUnits.plausibleVoltageMv(r.voltageMv)) return null
        val wattsEnergy = energy.toDouble() * 3.6e-3 / dt
        if (wattsEnergy < 0.05) return null
        val v = r.voltageMv / 1000.0
        val asMicro = abs(r.rawCurrent / 1e6 * v)
        val asMilli = abs(r.rawCurrent / 1e3 * v)
        return pick(wattsEnergy, asMicro, asMilli)?.let { it to ScaleSource.Energy }
    }

    /** Level drop × the assumed pack size, compared with the raw current read as mA / as µA. */
    private fun fromCapacity(p: Reading, r: Reading): Pair<CurrentScale, ScaleSource>? {
        val dt = r.time - p.time
        if (dt !in 60_000..1_200_000) return null
        if (!sameState(p, r)) return null
        if (p.capacityPct !in 1..100 || r.capacityPct !in 1..100) return null
        val drop = abs(r.capacityPct - p.capacityPct)
        if (drop < 1 || r.rawCurrent == 0) return null
        val hours = dt / 3_600_000.0
        val expectedMa = assumedMah.toDouble() * drop / 100.0 / hours
        if (expectedMa < 20) return null
        val asMicro = abs(r.rawCurrent / 1e3)          // µA read as mA
        val asMilli = abs(r.rawCurrent).toDouble()     // mA read as mA
        return pick(expectedMa, asMicro, asMilli)?.let { it to ScaleSource.CapacityRate }
    }

    /** Same charger state, same status, same plug — no plug/unplug or charge-start inside the window. */
    private fun sameState(p: Reading, r: Reading): Boolean =
        p.charging == r.charging && p.plugged == r.plugged && p.status == r.status

    /** Accepts only when one candidate is within 3× of [target] and the other is at least 10× away. */
    private fun pick(target: Double, asMicro: Double, asMilli: Double): CurrentScale? {
        if (target <= 0.0 || asMicro <= 0.0 || asMilli <= 0.0) return null
        val m = asMicro / target
        val i = asMilli / target
        val microOk = m in (1 / 3.0)..3.0
        val milliOk = i in (1 / 3.0)..3.0
        return when {
            microOk && !milliOk && i !in 0.1..10.0 -> CurrentScale.Micro
            milliOk && !microOk && m !in 0.1..10.0 -> CurrentScale.Milli
            else -> null
        }
    }
}

/** The decision plus the values it produced, for one reading. */
data class Resolved(
    val decision: UnitDecision,
    val currentMa: Double,
    val averageMa: Double,
)

/**
 * The unit decision for this device: the Settings override wins, then what was learned on this device,
 * then the Android default (µA). The learned values are stored per model so they survive the process,
 * and the current sign is learned the same way instead of the old one-shot guess.
 */
class UnitResolver(
    context: Context,
    private val settings: SettingsStore,
) {
    private val prefs = context.getSharedPreferences("units", Context.MODE_PRIVATE)
    private val key = (Build.MODEL + "|" + Build.DEVICE).lowercase()

    private val detector = CurrentUnitDetector(assumedMah = assumedMah(context))
    private val sign = SignDetector()

    private var generation = 0
    private var lastScale: CurrentScale? = null
    private val _decision = MutableStateFlow(compute())
    val decision: StateFlow<UnitDecision> = _decision.asStateFlow()

    init {
        prefs.getString("$key/scale", null)?.let { name ->
            val s = runCatching { CurrentScale.valueOf(name) }.getOrNull()
            if (s != null) {
                detector.seed(s, ScaleSource.Learned)
                sign.seed(prefs.getBoolean("$key/sign", false))
            }
        }
        _decision.value = compute()
    }

    /** Feeds a raw reading and returns the current/average in mA already scaled, sign-corrected and validated. */
    fun resolve(r: CurrentUnitDetector.Reading): Resolved {
        val changed = detector.observe(r)
        val (scale, _) = effective()
        var ma = toMa(r.rawCurrent, scale)
        var avg = toMa(r.averageRawCurrent, scale)
        // A value the hardware cannot produce is no value at all — show "—" instead of 2850 W.
        if (!BatteryUnits.plausibleCurrentMa(ma)) ma = Double.NaN
        if (!BatteryUnits.plausibleCurrentMa(avg)) avg = Double.NaN
        val signChanged = sign.observe(r, ma)
        val out = if (sign.flipped) -ma else ma
        val outAvg = if (sign.flipped) -avg else avg
        if (changed) prefs.edit().putString("$key/scale", scale.name).apply()
        if (signChanged) prefs.edit().putBoolean("$key/sign", sign.flipped).apply()
        val next = compute()
        if (next != _decision.value) _decision.value = next
        return Resolved(next, out, outAvg)
    }

    /** mA of a raw CURRENT_NOW value, without the sanity ceiling. */
    fun toMa(raw: Int, scale: CurrentScale): Double = when {
        raw == Int.MIN_VALUE || raw == 0 -> Double.NaN
        scale == CurrentScale.Micro -> raw / 1000.0
        else -> raw.toDouble()
    }

    /** The scale in force right now, plus where it came from. */
    fun effective(): Pair<CurrentScale, ScaleSource> = when (settings.current().currentUnits) {
        CurrentUnits.Micro -> CurrentScale.Micro to ScaleSource.Override
        CurrentUnits.Milli -> CurrentScale.Milli to ScaleSource.Override
        CurrentUnits.Auto -> detector.decided?.let { it to detector.source } ?: (CurrentScale.Micro to ScaleSource.Default)
    }

    private fun compute(): UnitDecision {
        val (scale, source) = effective()
        if (lastScale != scale) {
            generation++
            lastScale = scale
        }
        return UnitDecision(scale, source, sign.flipped, generation)
    }

    /**
     * The charge counter is not always in µAh either; when it is not and the kernel exposes `charge_full`,
     * the pack size is known. Otherwise the usual 5000 mAh phone battery is assumed — a 1000× error is
     * still impossible to mistake for a normal one.
     */
    private fun assumedMah(context: Context): Int {
        val full = runCatching {
            java.io.File("/sys/class/power_supply/battery/charge_full").readText().trim().toLong()
        }.getOrNull() ?: return 5_000
        if (full <= 0) return 5_000
        // µAh normally; some kernels already expose mAh.
        val mah = if (full > 100_000) (full / 1000).toInt() else full.toInt()
        return mah.takeIf { it in 500..50_000 } ?: 5_000
    }
}

/**
 * Learns whether the kernel reports a discharge as positive. The old code guessed once per process from the
 * first discharging sample and never re-checked, so one bad sample stayed wrong for the whole run.
 */
class SignDetector {
    var flipped: Boolean = false
        private set

    private var pending: Boolean? = null
    private var votes = 0

    fun seed(value: Boolean) {
        flipped = value
        pending = null
        votes = 0
    }

    /** Returns true when the sign decision changed. */
    fun observe(r: CurrentUnitDetector.Reading, ma: Double): Boolean {
        // Only a real, on-battery, measurable draw says anything about the sign.
        if (r.charging || ma.isNaN() || abs(ma) < 50) return false
        val shouldFlip = ma > 0
        if (shouldFlip == flipped) {
            pending = null
            votes = 0
            return false
        }
        if (shouldFlip == pending) votes++ else {
            pending = shouldFlip
            votes = 1
        }
        if (votes < 3) return false
        flipped = shouldFlip
        pending = null
        votes = 0
        return true
    }
}
