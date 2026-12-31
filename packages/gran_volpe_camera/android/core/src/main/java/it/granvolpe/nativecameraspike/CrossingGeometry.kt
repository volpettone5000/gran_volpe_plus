package it.granvolpe.nativecameraspike

enum class MotionDirection { LEFT_TO_RIGHT, RIGHT_TO_LEFT, TOP_TO_BOTTOM, BOTTOM_TO_TOP, BOTH, UNKNOWN }

data class LineCrossing(
    val fraction: Float,
    val point: NormalizedPoint,
    val segmentFraction: Float,
    val fromSide: Int,
    val toSide: Int,
)

object FinishLineGeometry {
    fun signedDistance(line: FinishLine, point: NormalizedPoint): Float {
        val dx = line.b.x - line.a.x
        val dy = line.b.y - line.a.y
        return (dx * (point.y - line.a.y) - dy * (point.x - line.a.x)) /
            kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
    }

    fun intersection(line: FinishLine, from: NormalizedPoint, to: NormalizedPoint): LineCrossing? {
        val d0 = signedDistance(line, from)
        val d1 = signedDistance(line, to)
        if (d0 == d1 || d0 * d1 > 0f) return null
        val fraction = (d0 / (d0 - d1)).coerceIn(0f, 1f)
        val x = from.x + (to.x - from.x) * fraction
        val y = from.y + (to.y - from.y) * fraction
        val dx = line.b.x - line.a.x
        val dy = line.b.y - line.a.y
        val lengthSquared = dx * dx + dy * dy
        val segmentFraction = ((x - line.a.x) * dx + (y - line.a.y) * dy) / lengthSquared
        return LineCrossing(
            fraction,
            NormalizedPoint(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f)),
            segmentFraction,
            if (d0 < 0f) -1 else 1,
            if (d1 < 0f) -1 else 1,
        )
    }
}
