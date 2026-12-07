package avn.app.vision

/**
 * WS06-05 / AVN-44: the "approaching" flag on a vehicle track, from the trend of its box area
 * (the blueprint calls this component `ApproachDetector`, docs/architecture.md WS-06).
 *
 * A track is flagged when, over its recent history (at most `historySize` boxes):
 * - the label is a vehicle ([VehicleLabels]: the real detector's `transportation`, or car, bus, ...);
 * - there are at least `approachMinObservations` boxes spanning at least `approachMinSpanMs`;
 * - at least two thirds of the frame-to-frame steps grow the area (sustained, not one jump); and
 * - the mean area of the later half is at least `approachGrowthRatio` times the earlier half
 *   (`approachGrowthRatioWhileMoving` while the user walks, because walking towards a parked car
 *   grows its box too).
 *
 * The result is a yes/no trend only. Nothing here computes or returns a speed, a distance in
 * meters or a time-to-collision, and nothing downstream may derive one from it (CLAUDE.md safety
 * rule). Static, receding and sideways-moving vehicles are never flagged; neither is any
 * non-vehicle, however fast it grows. Labelled clips: `tests/fixtures/approach/`, results in
 * `computer_vision/eval/approach_flag_report.md`.
 */
class ApproachFlag(private val config: TrackerConfig = TrackerConfig.load()) {
    fun isApproaching(history: List<Detection>, userMoving: Boolean): Boolean {
        if (history.size < config.approachMinObservations || !history.last().label.isVehicle()) return false
        val first = history.first()
        val last = history.last()
        if (last.timestampMs - first.timestampMs < config.approachMinSpanMs) return false

        val half = history.size / 2
        val earlyArea = history.take(half).map(::area).average()
        val lateArea = history.takeLast(half).map(::area).average()
        if (earlyArea <= 0.0 || lateArea <= earlyArea) return false

        val positiveSteps = history.zipWithNext().count { (a, b) -> area(b) > area(a) }
        val requiredPositiveSteps = (history.size - 1) * 2 / 3
        val growthThreshold = if (userMoving) config.approachGrowthRatioWhileMoving else config.approachGrowthRatio
        return positiveSteps >= requiredPositiveSteps && lateArea / earlyArea >= growthThreshold
    }

    private fun area(box: Detection): Double = box.w.toDouble() * box.h.toDouble()
}

private fun String.isVehicle(): Boolean = VehicleLabels.isVehicle(this)
