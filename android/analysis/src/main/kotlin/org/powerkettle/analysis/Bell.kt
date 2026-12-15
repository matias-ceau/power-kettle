package org.powerkettle.analysis

import java.math.BigDecimal
import java.math.MathContext
import kotlin.math.PI
import kotlin.math.sqrt

/*
 * Kettlebell geometry model (spec 3.4): ball + flats + inverted-U handle (port of `bell.py`).
 * All results are SI (metres, kilograms); profile fields are in cm. Bell frame: x outward normal
 * of the front flat, z bell-up (base -> handle).
 */

private val FIELD_NAMES = listOf(
    "mass_kg", "circumference_cm", "bottom_flat_diam_cm", "side_flat_diam_cm",
    "handle_clearance_cm", "handle_tube_circumference_cm", "handle_length_cm", "handle_bar_cm",
    "device_thickness_cm",
)

/** Python's `format(v, "g")` (six significant digits, no trailing zeros) for the plain-notation range. */
private fun fmtG(v: Double): String =
    if (v.isNaN() || v.isInfinite()) v.toString()
    else BigDecimal(v).round(MathContext(6)).stripTrailingZeros().toPlainString()

data class BellProfile(
    val massKg: Double = 32.0,
    val circumferenceCm: Double = 63.0,
    val bottomFlatDiamCm: Double = 12.0,
    val sideFlatDiamCm: Double = 10.0,
    val handleClearanceCm: Double = 9.0,
    val handleTubeCircumferenceCm: Double = 13.0,
    val handleLengthCm: Double = 44.0,
    val handleBarCm: Double = 16.0,
    val deviceThicknessCm: Double = 1.0,
) {
    init {
        // IllegalArgumentException for a profile no bell can have (every size and the mass
        // positive, the thickness of the device not negative, the flats narrower than the ball).
        val values = values()
        for ((i, name) in FIELD_NAMES.withIndex()) {
            val v = values[i]
            if (!(v.isFinite() && (if (name == "device_thickness_cm") v >= 0 else v > 0))) {
                throw IllegalArgumentException("bell profile: $name must be a positive number, got $v")
            }
        }
        val ball = circumferenceCm / PI
        for ((diam, label) in listOf(bottomFlatDiamCm to "bottom flat", sideFlatDiamCm to "side flat")) {
            if (diam >= ball) {
                throw IllegalArgumentException(
                    "bell profile: $label Ø ${fmtG(diam)} cm must be smaller than the ball Ø " +
                        "${"%.1f".format(java.util.Locale.ROOT, ball)} cm (circumference ${fmtG(circumferenceCm)} cm)")
            }
        }
    }

    private fun values() = doubleArrayOf(
        massKg, circumferenceCm, bottomFlatDiamCm, sideFlatDiamCm, handleClearanceCm,
        handleTubeCircumferenceCm, handleLengthCm, handleBarCm, deviceThicknessCm,
    )

    /** Field values keyed by the Python field names, so stored profiles stay compatible. */
    fun toMap(): Map<String, Double> = FIELD_NAMES.zip(values().toList()).toMap()

    /** Ball radius, m. */
    val ballRadiusM: Double get() = circumferenceCm / (2.0 * PI) / 100.0

    /** Distance from ball centre to each (front/back) side flat. */
    val sideFlatDistanceM: Double get() = flatDistanceM(sideFlatDiamCm)

    /** Height of the centre of mass above the ball centre (uniform density). */
    val comOffsetM: Double
        get() {
            val parts = parts()
            var vol = 0.0
            for (p in parts) vol += p.first
            var moment = 0.0
            for (p in parts) moment += p.first * p.second
            return moment / vol
        }

    fun modelMassKg(density: Double = 7100.0): Double {
        var vol = 0.0
        for (p in parts()) vol += p.first
        return density * vol
    }

    /** Vector from COM to sensor in the bell frame (outward x, bell-up z). */
    fun leverArmBellM(): DoubleArray =
        doubleArrayOf(sideFlatDistanceM + deviceThicknessCm / 100.0, 0.0, -comOffsetM)

    private fun flatDistanceM(diamCm: Double): Double {
        val r = ballRadiusM
        val h = diamCm / 200.0
        return sqrt(r * r - h * h)
    }

    /** Spherical cap cut at distance d from centre: (volume, centroid distance from centre). */
    private fun cap(r: Double, d: Double): Pair<Double, Double> {
        val h = r - d
        val vol = PI * h * h * (3.0 * r - h) / 3.0
        val cen = 3.0 * (2.0 * r - h) * (2.0 * r - h) / (4.0 * (3.0 * r - h))
        return vol to cen
    }

    /** Solid parts as (volume_m3, centroid_z_m) relative to ball centre. */
    private fun parts(): List<Pair<Double, Double>> {
        val r = ballRadiusM
        val parts = ArrayList<Pair<Double, Double>>()
        parts.add(4.0 / 3.0 * PI * r * r * r to 0.0)
        val (vb, cb) = cap(r, flatDistanceM(bottomFlatDiamCm))
        parts.add(-vb to -cb)
        val (vs, _) = cap(r, sideFlatDistanceM)
        parts.add(-2.0 * vs to 0.0) // caps on +/-x: no z moment

        val rt = handleTubeCircumferenceCm / (2.0 * PI) / 100.0
        val area = PI * rt * rt
        val bar = handleBarCm / 100.0
        val leg = (handleLengthCm / 100.0 - bar) / 2.0
        val zTop = r + handleClearanceCm / 100.0 + rt
        parts.add(area * bar to zTop)
        parts.add(2.0 * area * leg to zTop - leg / 2.0)
        return parts
    }

    companion object {
        /** Profile from a map of field values (cm, kg); IllegalArgumentException for an unknown key or an invalid profile. */
        fun fromMap(d: Map<String, Double>): BellProfile {
            val unknown = d.keys.filter { it !in FIELD_NAMES }.sorted()
            if (unknown.isNotEmpty()) {
                throw IllegalArgumentException(
                    "bell profile: unknown field(s) ${unknown.joinToString(", ")} " +
                        "(known: ${FIELD_NAMES.sorted().joinToString(", ")})")
            }
            val def = BellProfile()
            fun f(name: String, default: Double) = d[name] ?: default
            return BellProfile(
                massKg = f("mass_kg", def.massKg),
                circumferenceCm = f("circumference_cm", def.circumferenceCm),
                bottomFlatDiamCm = f("bottom_flat_diam_cm", def.bottomFlatDiamCm),
                sideFlatDiamCm = f("side_flat_diam_cm", def.sideFlatDiamCm),
                handleClearanceCm = f("handle_clearance_cm", def.handleClearanceCm),
                handleTubeCircumferenceCm = f("handle_tube_circumference_cm", def.handleTubeCircumferenceCm),
                handleLengthCm = f("handle_length_cm", def.handleLengthCm),
                handleBarCm = f("handle_bar_cm", def.handleBarCm),
                deviceThicknessCm = f("device_thickness_cm", def.deviceThicknessCm),
            )
        }
    }
}
