package avn.app.vision

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Notion test name: approach_flag_test (WS06-05 / AVN-44). Unit cases for [ApproachFlag] with
 * the shipped `config/tracker.json`, then every labelled clip in `tests/fixtures/approach/` replayed
 * through the real [IouTracker]. The flag is a trend only: true for a vehicle whose box keeps
 * growing, false for static, receding, sideways, too-brief and non-vehicle tracks.
 */
class ApproachFlagTest {
    private val config = TrackerConfig.load()
    private val detector = ApproachFlag(config)
    private val dir = File(System.getProperty("avn.repoRoot"), "tests/fixtures/approach")

    /** One box per 100 ms, area multiplied by [areaStep] each frame (side scales by its square root). */
    private fun history(label: String, frames: Int, areaStep: Double, jitter: List<Double> = emptyList()) =
        (0 until frames).map { i ->
            val k = Math.sqrt(Math.pow(areaStep, i.toDouble())) * (1 + jitter.getOrElse(i) { 0.0 })
            Detection(label, 0.8f, 400f, 900f, (200 * k).toFloat(), (150 * k).toFloat(), i * 100L)
        }

    @Test
    fun theShippedConfigIsTheOneDocumented() {
        assertEquals(5, config.approachMinObservations)
        assertEquals(350L, config.approachMinSpanMs)
        assertEquals(1.35f, config.approachGrowthRatio)
        assertEquals(1.65f, config.approachGrowthRatioWhileMoving)
        assertEquals(10, config.historySize) // 1 s at 10 fps (AVN-44; was 6)
    }

    @Test
    fun aVehicleWhoseBoxKeepsGrowingIsFlagged() {
        assertTrue(detector.isApproaching(history("transportation", 6, 1.15), userMoving = false))
        assertTrue(detector.isApproaching(history("car", 6, 1.15), userMoving = false))
    }

    @Test
    fun aStaticVehicleIsNotFlaggedEvenWithDetectorJitter() {
        assertFalse(detector.isApproaching(history("car", 6, 1.0), userMoving = false))
        val jitter = listOf(0.05, -0.05, 0.04, -0.04, 0.05, -0.03)
        assertFalse(detector.isApproaching(history("car", 6, 1.0, jitter), userMoving = false))
    }

    @Test
    fun aRecedingVehicleIsNotFlagged() {
        assertFalse(detector.isApproaching(history("car", 6, 0.85), userMoving = false))
    }

    @Test
    fun tooFewObservationsOrTooShortASpanIsNotFlagged() {
        assertFalse(detector.isApproaching(history("car", 4, 1.3), userMoving = false))
        val fast = history("car", 6, 1.3).mapIndexed { i, d -> d.copy(timestampMs = i * 50L) } // 250 ms < 350
        assertFalse(detector.isApproaching(fast, userMoving = false))
    }

    @Test
    fun oneBigJumpIsNotSustainedGrowth() {
        // Flat, flat, flat, then a single 3x jump (a re-detection or a box merge), then flat.
        val steps = listOf(1.0, 1.0, 1.0, 3.0, 1.0, 1.0)
        var k = 1.0
        val jump = steps.mapIndexed { i, s ->
            k *= Math.sqrt(s)
            Detection("car", 0.8f, 400f, 900f, (200 * k).toFloat(), (150 * k).toFloat(), i * 100L)
        }
        assertFalse(detector.isApproaching(jump, userMoving = false))
    }

    @Test
    fun walkingNeedsMoreGrowthThanStandingStill() {
        // ~1.1x area per frame: late/early half ratio ~1.33^... between the two thresholds.
        val moderate = history("car", 6, 1.12)
        assertTrue(detector.isApproaching(moderate, userMoving = false))
        assertFalse(detector.isApproaching(moderate, userMoving = true))
        assertTrue(detector.isApproaching(history("car", 6, 1.25), userMoving = true))
    }

    @Test
    fun aNonVehicleIsNeverFlaggedHoweverFastItGrows() {
        listOf("person", "chair", "bench", "pothole").forEach {
            assertFalse(it, detector.isApproaching(history(it, 6, 1.5), userMoving = false))
        }
    }

    @Test
    fun theTrackCarriesAYesNoFlagAndNoSpeedOrTimeToCollision() {
        val fields = Track::class.java.declaredFields.map { it.name.lowercase() }
        listOf("speed", "velocity", "ttc", "collision", "meter", "seconds").forEach { banned ->
            assertTrue("Track must not carry '$banned': $fields", fields.none { banned in it })
        }
        assertEquals(Boolean::class.javaPrimitiveType, Track::class.java.getDeclaredField("approaching").type)
    }

    @Test
    fun everyLabelledClipGivesItsLabelledFlag() {
        val labels = Json.parseToJsonElement(
            File(dir, "labels.json").readText()
        ).jsonObject.getValue("clips").jsonObject
        assertEquals(11, labels.size)
        val wrong = mutableListOf<String>()
        labels.forEach { (name, label) ->
            val fields = label.jsonObject
            val truth = fields.getValue("approaching").jsonPrimitive.boolean
            val expected = fields.getValue("flagExpected").jsonPrimitive.boolean
            val moving = fields.getValue("userMoving").jsonPrimitive.boolean
            if (truth !=
                expected
            ) {
                assertTrue("$name: a flag that differs from the truth needs knownMiss", "knownMiss" in fields)
            }
            val result = replay(File(dir, "$name.json"), moving)
            println("approach_flag_test $name truth=$truth userMoving=$moving ${result.summary()}")
            if (result.flagged != expected) wrong += "$name: expected $expected, got ${result.flagged}"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun theWs0503CarFromRightClipIsFlaggedToo() {
        val result =
            replay(File(System.getProperty("avn.repoRoot"), "tests/fixtures/detections/car_from_right.json"), false)
        println("approach_flag_test car_from_right (WS05-03) truth=true userMoving=false ${result.summary()}")
        assertTrue(result.flagged)
    }

    /** [flagged]: the flag was raised at some frame, which is what makes the engine speak the alert. */
    private data class Replay(val flagged: Boolean, val firstFlagMs: Long?, val flaggedFrames: Int, val frames: Int) {
        fun summary() = "flagged=$flagged firstFlagMs=$firstFlagMs flaggedFrames=$flaggedFrames/$frames"
    }

    /** Whether, and from when, the clip's one object is flagged while it is tracked. */
    private fun replay(file: File, userMoving: Boolean): Replay {
        val sequence = DetectionSequences.parse(file.readText())
        val tracker = IouTracker(config, isUserMoving = { userMoving })
        var firstFlagMs: Long? = null
        var flaggedFrames = 0
        val ids = mutableSetOf<Int>()
        sequence.frames.forEach { frame ->
            val tracks = tracker.update(frame.detections, frame.timestampMs)
            tracks.forEach { ids += it.id }
            if (tracks.firstOrNull()?.approaching == true) {
                flaggedFrames++
                if (firstFlagMs == null) firstFlagMs = frame.timestampMs
            }
        }
        assertTrue("${file.name}: one object must keep one track id, got $ids", ids.size <= 1)
        return Replay(firstFlagMs != null, firstFlagMs, flaggedFrames, sequence.frames.size)
    }
}
