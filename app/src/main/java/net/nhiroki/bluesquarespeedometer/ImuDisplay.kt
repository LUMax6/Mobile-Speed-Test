package net.nhiroki.bluesquarespeedometer

data class ImuPlotPoint(val seconds: Double, val degrees: Double)
data class ImuDisplay(
    val rollDeg: Double, val rateDegS: Double, val alphaDegS2: Double,
    val x: Double, val y: Double, val z: Double,
    val description: String, val plot: List<ImuPlotPoint>,
    val headingDeg: Double, val headingRateDegS: Double, val headingReference: String
)
