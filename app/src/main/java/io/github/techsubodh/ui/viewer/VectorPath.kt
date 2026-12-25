package io.github.techsubodh.ui.viewer

import android.graphics.Path
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Parser for the `android:pathData` mini-language used by `<vector>` drawables.
 * Supports M/L/H/V/C/S/Q/T/A/Z in both absolute and relative form, including
 * repeated coordinate groups and scientific notation.
 *
 * The framework keeps its own parser behind a hidden API, so this one is
 * self-contained and works on every supported API level.
 */
internal object VectorPath {

    @JvmStatic
    fun parse(data: String?): Path {
        val path = Path()
        if (data.isNullOrEmpty()) return path
        val pos = intArrayOf(0)
        val len = data.length
        var command = '\u0000'
        var cx = 0f
        var cy = 0f // current point
        var sx = 0f
        var sy = 0f // start of current sub path
        var lastCx = 0f
        var lastCy = 0f // last cubic control point (absolute)
        var lastQx = 0f
        var lastQy = 0f // last quadratic control point (absolute)

        while (true) {
            skipSeparators(data, pos)
            if (pos[0] >= len) break
            val loopStart = pos[0]
            val c = data[pos[0]]
            if (isCommand(c)) {
                command = c
                pos[0]++
            } else if (command == '\u0000') {
                break
            } else {
                // Implicit repetition. The SVG spec turns a repeated M into L.
                if (command == 'M') command = 'L'
                else if (command == 'm') command = 'l'
            }
            val relative = command.isLowerCase()
            val op = command.uppercaseChar()
            when (op) {
                'M' -> {
                    var x = number(data, pos)
                    var y = number(data, pos)
                    if (!x.isNaN() && !y.isNaN()) {
                        if (relative) {
                            x += cx
                            y += cy
                        }
                        path.moveTo(x, y)
                        cx = x
                        sx = x
                        cy = y
                        sy = y
                        // Extra coordinate pairs on an M command are implicit line-tos.
                        while (true) {
                            val save = pos[0]
                            var nx = number(data, pos)
                            var ny = number(data, pos)
                            if (nx.isNaN() || ny.isNaN()) {
                                pos[0] = save
                                break
                            }
                            if (relative) {
                                nx += cx
                                ny += cy
                            }
                            path.lineTo(nx, ny)
                            cx = nx
                            cy = ny
                        }
                    }
                }

                'L' -> {
                    while (true) {
                        val save = pos[0]
                        var x = number(data, pos)
                        var y = number(data, pos)
                        if (x.isNaN() || y.isNaN()) {
                            pos[0] = save
                            break
                        }
                        if (relative) {
                            x += cx
                            y += cy
                        }
                        path.lineTo(x, y)
                        cx = x
                        cy = y
                    }
                }

                'H' -> {
                    while (true) {
                        val save = pos[0]
                        var x = number(data, pos)
                        if (x.isNaN()) {
                            pos[0] = save
                            break
                        }
                        if (relative) x += cx
                        path.lineTo(x, cy)
                        cx = x
                    }
                }

                'V' -> {
                    while (true) {
                        val save = pos[0]
                        var y = number(data, pos)
                        if (y.isNaN()) {
                            pos[0] = save
                            break
                        }
                        if (relative) y += cy
                        path.lineTo(cx, y)
                        cy = y
                    }
                }

                'C' -> {
                    while (true) {
                        val save = pos[0]
                        var x1 = number(data, pos)
                        var y1 = number(data, pos)
                        var x2 = number(data, pos)
                        var y2 = number(data, pos)
                        var x = number(data, pos)
                        var y = number(data, pos)
                        if (x.isNaN() || y.isNaN() || x1.isNaN() || y1.isNaN() || x2.isNaN() || y2.isNaN()) {
                            pos[0] = save
                            break
                        }
                        if (relative) {
                            x1 += cx
                            y1 += cy
                            x2 += cx
                            y2 += cy
                            x += cx
                            y += cy
                        }
                        path.cubicTo(x1, y1, x2, y2, x, y)
                        lastCx = x2
                        lastCy = y2
                        cx = x
                        cy = y
                    }
                }

                'S' -> {
                    while (true) {
                        val save = pos[0]
                        var x2 = number(data, pos)
                        var y2 = number(data, pos)
                        var x = number(data, pos)
                        var y = number(data, pos)
                        if (x.isNaN() || y.isNaN() || x2.isNaN() || y2.isNaN()) {
                            pos[0] = save
                            break
                        }
                        val x1 = 2f * cx - lastCx
                        val y1 = 2f * cy - lastCy
                        if (relative) {
                            x2 += cx
                            y2 += cy
                            x += cx
                            y += cy
                        }
                        path.cubicTo(x1, y1, x2, y2, x, y)
                        lastCx = x2
                        lastCy = y2
                        cx = x
                        cy = y
                    }
                }

                'Q' -> {
                    while (true) {
                        val save = pos[0]
                        var x1 = number(data, pos)
                        var y1 = number(data, pos)
                        var x = number(data, pos)
                        var y = number(data, pos)
                        if (x.isNaN() || y.isNaN() || x1.isNaN() || y1.isNaN()) {
                            pos[0] = save
                            break
                        }
                        if (relative) {
                            x1 += cx
                            y1 += cy
                            x += cx
                            y += cy
                        }
                        path.quadTo(x1, y1, x, y)
                        lastQx = x1
                        lastQy = y1
                        cx = x
                        cy = y
                    }
                }

                'T' -> {
                    while (true) {
                        val save = pos[0]
                        var x = number(data, pos)
                        var y = number(data, pos)
                        if (x.isNaN() || y.isNaN()) {
                            pos[0] = save
                            break
                        }
                        val x1 = 2f * cx - lastQx
                        val y1 = 2f * cy - lastQy
                        if (relative) {
                            x += cx
                            y += cy
                        }
                        path.quadTo(x1, y1, x, y)
                        lastQx = x1
                        lastQy = y1
                        cx = x
                        cy = y
                    }
                }

                'A' -> {
                    while (true) {
                        val save = pos[0]
                        val rx = number(data, pos)
                        val ry = number(data, pos)
                        val rotation = number(data, pos)
                        val large = number(data, pos)
                        val sweep = number(data, pos)
                        var x = number(data, pos)
                        var y = number(data, pos)
                        if (x.isNaN() || y.isNaN() || rx.isNaN() || ry.isNaN() ||
                            rotation.isNaN() || large.isNaN() || sweep.isNaN()
                        ) {
                            pos[0] = save
                            break
                        }
                        if (relative) {
                            x += cx
                            y += cy
                        }
                        arcTo(path, cx, cy, x, y, rx, ry, rotation, large != 0f, sweep != 0f)
                        cx = x
                        cy = y
                    }
                }

                'Z' -> {
                    path.close()
                    cx = sx
                    cy = sy
                }

                else -> {
                    // Unknown command: skip one number so we cannot loop forever.
                    number(data, pos)
                }
            }
            // S/T reflect the last cubic/quadratic control point of the same type.
            if (op != 'C' && op != 'S') {
                lastCx = cx
                lastCy = cy
            }
            if (op != 'Q' && op != 'T') {
                lastQx = cx
                lastQy = cy
            }
            if (pos[0] == loopStart) {
                // Malformed non-command, non-number character: skip it to prevent an infinite loop.
                pos[0]++
            }
        }
        return path
    }

    /**
     * Endpoint parameterization of an elliptical arc, approximated with cubic
     * Beziers (at most 90 degrees each). Standard SVG implementation.
     */
    private fun arcTo(
        path: Path,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        rxIn: Float,
        ryIn: Float,
        rotationDeg: Float,
        largeArc: Boolean,
        sweep: Boolean,
    ) {
        if (x0 == x1 && y0 == y1) return
        var rx = abs(rxIn)
        var ry = abs(ryIn)
        if (rx == 0f || ry == 0f) {
            path.lineTo(x1, y1)
            return
        }
        val phi = Math.toRadians((rotationDeg % 360f).toDouble())
        val cosPhi = cos(phi)
        val sinPhi = sin(phi)
        val dx2 = (x0 - x1) / 2.0
        val dy2 = (y0 - y1) / 2.0
        val x1p = cosPhi * dx2 + sinPhi * dy2
        val y1p = -sinPhi * dx2 + cosPhi * dy2

        var rxs = rx * rx.toDouble()
        var rys = ry * ry.toDouble()
        val x1ps = x1p * x1p
        val y1ps = y1p * y1p
        val cr = x1ps / rxs + y1ps / rys
        if (cr > 1.0) {
            val s = sqrt(cr)
            rx = (rx * s).toFloat()
            ry = (ry * s).toFloat()
            rxs = rx * rx.toDouble()
            rys = ry * ry.toDouble()
        }
        val dq = rxs * y1ps + rys * x1ps
        val pq = max(0.0, (rxs * rys - dq) / max(dq, 1e-12))
        var q = sqrt(pq)
        if (largeArc == sweep) q = -q
        val cxp = q * rx * y1p / ry
        val cyp = -q * ry * x1p / rx
        val cx = cosPhi * cxp - sinPhi * cyp + (x0 + x1) / 2.0
        val cy = sinPhi * cxp + cosPhi * cyp + (y0 + y1) / 2.0

        val ux = (x1p - cxp) / rx
        val uy = (y1p - cyp) / ry
        val vx = (-x1p - cxp) / rx
        val vy = (-y1p - cyp) / ry
        val theta1 = atan2(uy, ux)
        var dtheta = angleBetween(ux, uy, vx, vy)
        if (!sweep && dtheta > 0) dtheta -= PI * 2.0
        else if (sweep && dtheta < 0) dtheta += PI * 2.0

        val segments = max(1, ceil(abs(dtheta) / (PI / 2.0)).toInt())
        val delta = dtheta / segments
        val t = (4.0 / 3.0) * tan(delta / 4.0)
        for (i in 0 until segments) {
            val a = theta1 + i * delta
            val b = a + delta
            val e1x = rx * cos(a)
            val e1y = ry * sin(a)
            val e2x = rx * cos(b)
            val e2y = ry * sin(b)
            val d1x = -rx * sin(a)
            val d1y = ry * cos(a)
            val d2x = -rx * sin(b)
            val d2y = ry * cos(b)
            val c1x = e1x + t * d1x
            val c1y = e1y + t * d1y
            val c2x = e2x - t * d2x
            val c2y = e2y - t * d2y
            path.cubicTo(
                (cosPhi * c1x - sinPhi * c1y + cx).toFloat(),
                (sinPhi * c1x + cosPhi * c1y + cy).toFloat(),
                (cosPhi * c2x - sinPhi * c2y + cx).toFloat(),
                (sinPhi * c2x + cosPhi * c2y + cy).toFloat(),
                (cosPhi * e2x - sinPhi * e2y + cx).toFloat(),
                (sinPhi * e2x + cosPhi * e2y + cy).toFloat(),
            )
        }
    }

    private fun angleBetween(ux: Double, uy: Double, vx: Double, vy: Double): Double {
        val dot = ux * vx + uy * vy
        val len = sqrt((ux * ux + uy * uy) * (vx * vx + vy * vy))
        val cosValue = if (len == 0.0) 1.0 else max(-1.0, min(1.0, dot / len))
        var a = acos(cosValue)
        if (ux * vy - uy * vx < 0.0) a = -a
        return a
    }

    private fun isCommand(c: Char): Boolean = c in 'A'..'Z' || c in 'a'..'z'

    private fun skipSeparators(s: String, pos: IntArray) {
        val n = s.length
        while (pos[0] < n) {
            val c = s[pos[0]]
            if (c == ' ' || c == ',' || c == '\n' || c == '\r' || c == '\t') pos[0]++
            else break
        }
    }

    /** Reads one float, or NaN when the next token is not a number. */
    private fun number(s: String, pos: IntArray): Float {
        skipSeparators(s, pos)
        val n = s.length
        val start = pos[0]
        if (pos[0] < n && (s[pos[0]] == '+' || s[pos[0]] == '-')) pos[0]++
        var dot = false
        var exponent = false
        var digit = false
        while (pos[0] < n) {
            val c = s[pos[0]]
            when {
                c in '0'..'9' -> {
                    digit = true
                    pos[0]++
                }

                c == '.' && !dot && !exponent -> {
                    dot = true
                    pos[0]++
                }

                (c == 'e' || c == 'E') && !exponent && digit -> {
                    exponent = true
                    pos[0]++
                    if (pos[0] < n && (s[pos[0]] == '+' || s[pos[0]] == '-')) pos[0]++
                }

                else -> break
            }
        }
        if (start == pos[0] || !digit) return Float.NaN
        return try {
            val v = s.substring(start, pos[0]).toFloat()
            if (v.isFinite()) v else Float.NaN
        } catch (_: NumberFormatException) {
            Float.NaN
        }
    }
}
