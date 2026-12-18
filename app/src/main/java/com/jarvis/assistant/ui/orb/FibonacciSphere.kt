package com.jarvis.assistant.ui.orb

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Generates 700 evenly distributed unit-sphere points and projects them from 3D to 2D.
 */
class FibonacciSphere(pointCount: Int = DEFAULT_POINT_COUNT) {

    data class Point3D(val x: Float, val y: Float, val z: Float)

    data class ProjectedPoint(
        val screenX: Float,
        val screenY: Float,
        val depth: Float,
        val perspective: Float
    )

    val points: List<Point3D> = buildPoints(pointCount)

    fun project(
        point: Point3D,
        angleY: Float,
        angleX: Float,
        radiusPx: Float,
        centerX: Float,
        centerY: Float
    ): ProjectedPoint {
        val cosY = cos(angleY)
        val sinY = sin(angleY)
        val x1 = point.x * cosY + point.z * sinY
        val z1 = -point.x * sinY + point.z * cosY

        val cosX = cos(angleX)
        val sinX = sin(angleX)
        val y2 = point.y * cosX - z1 * sinX
        val z2 = point.y * sinX + z1 * cosX

        val perspective = 2.8f / (2.8f - z2 * 0.6f)
        val sx = centerX + x1 * radiusPx * perspective
        val sy = centerY + y2 * radiusPx * perspective
        return ProjectedPoint(
            screenX = sx,
            screenY = sy,
            depth = z2,
            perspective = perspective
        )
    }

    private fun buildPoints(count: Int): List<Point3D> {
        val goldenAngle = PI * (3.0 - sqrt(5.0))
        val result = ArrayList<Point3D>(count)
        for (i in 0 until count) {
            val y = 1.0 - (i.toDouble() / (count - 1).coerceAtLeast(1)) * 2.0
            val r = sqrt((1.0 - y * y).coerceAtLeast(0.0))
            val theta = goldenAngle * i
            val x = cos(theta) * r
            val z = sin(theta) * r
            result.add(Point3D(x.toFloat(), y.toFloat(), z.toFloat()))
        }
        return result
    }

    companion object {
        const val DEFAULT_POINT_COUNT = 700
    }
}
