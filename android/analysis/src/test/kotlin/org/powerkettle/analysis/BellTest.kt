package org.powerkettle.analysis

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BellTest {
    private fun near(expected: Double, actual: Double, tol: Double) =
        assertTrue(kotlin.math.abs(expected - actual) <= tol, "expected $expected +- $tol, got $actual")

    @Test
    fun bellMatchesHandCalculation() {
        val b = BellProfile()
        near(0.10027, b.ballRadiusM, 1e-4)
        near(0.0869, b.sideFlatDistanceM, 2e-4)
        near(0.0237, b.comOffsetM, 1.5e-3)
        near(32.6, b.modelMassKg(), 0.4)
        val lever = b.leverArmBellM()
        near(0.0969, lever[0], 2e-3)
        near(0.0, lever[1], 2e-3)
        near(-0.0237, lever[2], 2e-3)
    }

    @Test
    fun bellMapRoundtrip() {
        val b = BellProfile(deviceThicknessCm = 1.5)
        assertEquals(b, BellProfile.fromMap(b.toMap()))
        assertEquals(
            setOf("mass_kg", "circumference_cm", "bottom_flat_diam_cm", "side_flat_diam_cm",
                "handle_clearance_cm", "handle_tube_circumference_cm", "handle_length_cm",
                "handle_bar_cm", "device_thickness_cm"),
            b.toMap().keys)
        assertEquals(1.5, b.toMap()["device_thickness_cm"])
    }

    @Test
    fun bellFromMapRejectsUnknownKeys() {
        val e = assertFailsWith<IllegalArgumentException> { BellProfile.fromMap(mapOf("mass" to 24.0)) }
        assertContains(e.message!!, "mass")
    }

    @Test
    fun bellFromMapTakesPartialMaps() {
        assertEquals(BellProfile(massKg = 24.0), BellProfile.fromMap(mapOf("mass_kg" to 24.0)))
    }

    @Test
    fun bellInvalidGeometry() {
        // ball diameter = 63 / pi = 20.05 cm
        fun bad(match: String, make: () -> BellProfile, fromMap: Map<String, Double>) {
            assertContains(assertFailsWith<IllegalArgumentException> { make() }.message!!, match)
            assertContains(assertFailsWith<IllegalArgumentException> { BellProfile.fromMap(fromMap) }.message!!, match)
        }
        bad("bottom flat", { BellProfile(bottomFlatDiamCm = 21.0) }, mapOf("bottom_flat_diam_cm" to 21.0))
        bad("side flat", { BellProfile(sideFlatDiamCm = 20.1) }, mapOf("side_flat_diam_cm" to 20.1))
        bad("circumference", { BellProfile(circumferenceCm = 0.0) }, mapOf("circumference_cm" to 0.0))
        bad("mass", { BellProfile(massKg = -1.0) }, mapOf("mass_kg" to -1.0))
        bad("mass", { BellProfile(massKg = Double.NaN) }, mapOf("mass_kg" to Double.NaN))
        assertContains(
            assertFailsWith<IllegalArgumentException> { BellProfile(sideFlatDiamCm = 20.1) }.message!!,
            "side flat Ø 20.1 cm must be smaller than the ball Ø 20.1 cm (circumference 63 cm)")
        BellProfile(deviceThicknessCm = 0.0) // thickness may be zero
    }
}
