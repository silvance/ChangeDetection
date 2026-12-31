package com.tscm.changedetection.seal

import java.io.File
import java.util.Random
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Renders make-believe photos of a bead seal so the vision code can be tested
 * without a phone or a printed case: a window of shaded beads a little below a
 * frame that carries the four corner marks, seen through a pinhole camera from
 * a chosen position, with adjustable lighting, noise, glare and blur.
 *
 * Lengths are millimetres. x runs right and y runs down across the seal; z
 * points out of it towards the camera.
 */

/** The beads under the window: where each one lies and what colour it is. */
class BeadPattern(
    val windowW: Double,
    val windowH: Double,
    val pitch: Double,
    val radius: Double,
    val cols: Int,
    val rows: Int,
    val x: DoubleArray,
    val y: DoubleArray,
    val colour: IntArray,
) {
    fun copy(colour: IntArray = this.colour.copyOf(), x: DoubleArray = this.x.copyOf(), y: DoubleArray = this.y.copyOf()) =
        BeadPattern(windowW, windowH, pitch, radius, cols, rows, x, y, colour)

    /** Index of the bead nearest the given point. */
    fun nearest(px: Double, py: Double): Int {
        var best = 0
        var bestD = Double.MAX_VALUE
        for (i in x.indices) {
            val d = (x[i] - px) * (x[i] - px) + (y[i] - py) * (y[i] - py)
            if (d < bestD) { bestD = d; best = i }
        }
        return best
    }

    companion object {
        val PALETTE = intArrayOf(0xD32F2F, 0x1976D2, 0xFBC02D, 0x388E3C, 0xF57C00, 0x7B1FA2, 0xECEFF1)

        fun random(seed: Long, windowW: Double = 80.0, windowH: Double = 50.0, pitch: Double = 3.2): BeadPattern {
            val rnd = Random(seed)
            val cols = floor(windowW / pitch).toInt()
            val rows = floor(windowH / pitch).toInt()
            val n = cols * rows
            val x = DoubleArray(n)
            val y = DoubleArray(n)
            val colour = IntArray(n)
            val jitter = pitch * 0.08
            for (r in 0 until rows) for (c in 0 until cols) {
                val i = r * cols + c
                x[i] = (c + 0.5) * pitch + (windowW - cols * pitch) / 2 + (rnd.nextDouble() - 0.5) * 2 * jitter
                y[i] = (r + 0.5) * pitch + (windowH - rows * pitch) / 2 + (rnd.nextDouble() - 0.5) * 2 * jitter
                colour[i] = PALETTE[rnd.nextInt(PALETTE.size)]
            }
            return BeadPattern(windowW, windowH, pitch, pitch * 0.47, cols, rows, x, y, colour)
        }
    }
}

/** Where the camera is and how the scene is lit for one photo. */
class Shot(
    /** Camera tilt away from straight-on, degrees, about the seal's x and y axes. */
    val tiltX: Double = 0.0,
    val tiltY: Double = 0.0,
    /** Rotation of the phone about the viewing direction, degrees. */
    val roll: Double = 0.0,
    val distance: Double = 260.0,
    /** Sideways aim error, mm. */
    val aimX: Double = 0.0,
    val aimY: Double = 0.0,
    val exposure: Double = 1.0,
    val whiteBalance: DoubleArray = doubleArrayOf(1.0, 1.0, 1.0),
    /** Brightness falls off by this fraction from one side of the frame to the other. */
    val gradient: Double = 0.0,
    val noise: Double = 2.0,
    /** Moves the shiny spot on each bead, in bead radii. */
    val lightX: Double = -0.3,
    val lightY: Double = -0.3,
    /** Radius of a washed-out glare patch as a fraction of image width; 0 for none. */
    val glare: Double = 0.0,
    val glareAtX: Double = 0.5,
    val glareAtY: Double = 0.5,
    /** Box-blur radius in pixels. */
    val blur: Int = 0,
    /** Halve the colour resolution the way a JPEG does (4:2:0). */
    val chromaSubsample: Boolean = true,
    val seed: Long = 1,
    val width: Int = 1600,
    val height: Int = 1200,
    val focal: Double = 2800.0,
)

class SyntheticSeal(
    val beads: BeadPattern,
    /** Depth of the bead layer below the surface carrying the marks. */
    val depth: Double = 2.0,
    /** Marks to leave off (0..3, clockwise from top-left), e.g. covered by a thumb. */
    val hiddenMarks: Set<Int> = emptySet(),
) {
    private val unit = 1.5                // one mark module
    private val markOffset = 9.0          // mark centre to window corner, each axis
    private val patchHalf = 7.5 * unit / 2 + 1.5

    val markCentres: List<Pair<Double, Double>> = listOf(
        Pair(-markOffset, -markOffset),
        Pair(beads.windowW + markOffset, -markOffset),
        Pair(beads.windowW + markOffset, beads.windowH + markOffset),
        Pair(-markOffset, beads.windowH + markOffset),
    )

    private class Camera(seal: SyntheticSeal, s: Shot) {
        val cx = s.width / 2.0
        val cy = s.height / 2.0
        val f = s.focal
        val px: Double; val py: Double; val pz: Double
        val fwd: DoubleArray; val right: DoubleArray; val down: DoubleArray

        init {
            val tx = Math.toRadians(s.tiltX)
            val ty = Math.toRadians(s.tiltY)
            val targetX = seal.beads.windowW / 2 + s.aimX
            val targetY = seal.beads.windowH / 2 + s.aimY
            px = targetX + s.distance * sin(ty) * cos(tx)
            py = targetY + s.distance * sin(tx)
            pz = s.distance * cos(tx) * cos(ty)
            fwd = normal(targetX - px, targetY - py, -pz)
            val roll = Math.toRadians(s.roll)
            val hint = doubleArrayOf(-sin(roll), cos(roll), 0.0)
            right = cross(fwd, hint).let { normal(it[0], it[1], it[2]) }
            down = cross(right, fwd)
        }

        fun project(x: Double, y: Double, z: Double): Pt {
            val vx = x - px; val vy = y - py; val vz = z - pz
            val depth = vx * fwd[0] + vy * fwd[1] + vz * fwd[2]
            return Pt(
                f * (vx * right[0] + vy * right[1] + vz * right[2]) / depth + cx,
                f * (vx * down[0] + vy * down[1] + vz * down[2]) / depth + cy,
            )
        }

        companion object {
            fun normal(x: Double, y: Double, z: Double): DoubleArray {
                val l = sqrt(x * x + y * y + z * z)
                return doubleArrayOf(x / l, y / l, z / l)
            }
            fun cross(a: DoubleArray, b: DoubleArray) = doubleArrayOf(
                a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]
            )
        }
    }

    /** Where the centres of the four marks land in the photo. */
    fun markCentresInPhoto(shot: Shot): List<Pt> {
        val cam = Camera(this, shot)
        return markCentres.map { cam.project(it.first, it.second, 0.0) }
    }

    /** Where a point on the bead layer lands in the photo. */
    fun beadInPhoto(shot: Shot, x: Double, y: Double): Pt = Camera(this, shot).project(x, y, -depth)

    fun render(shot: Shot): PixelImage {
        val cam = Camera(this, shot)
        val w = shot.width
        val h = shot.height
        val rgb = FloatArray(3 * w * h)
        val sample = FloatArray(3)
        val ss = 2
        for (py in 0 until h) for (px in 0 until w) {
            var r = 0f; var g = 0f; var b = 0f
            for (sy in 0 until ss) for (sx in 0 until ss) {
                val ix = px + (sx + 0.5) / ss - 0.5 - cam.cx
                val iy = py + (sy + 0.5) / ss - 0.5 - cam.cy
                val dx = cam.fwd[0] * cam.f + cam.right[0] * ix + cam.down[0] * iy
                val dy = cam.fwd[1] * cam.f + cam.right[1] * ix + cam.down[1] * iy
                val dz = cam.fwd[2] * cam.f + cam.right[2] * ix + cam.down[2] * iy
                val t0 = -cam.pz / dz
                val x0 = cam.px + t0 * dx
                val y0 = cam.py + t0 * dy
                if (x0 >= 0 && x0 <= beads.windowW && y0 >= 0 && y0 <= beads.windowH) {
                    // Through the window: carry on down to the bead layer.
                    val t1 = (-depth - cam.pz) / dz
                    beadColour(cam.px + t1 * dx, cam.py + t1 * dy, shot, sample)
                } else {
                    surfaceColour(x0, y0, sample)
                }
                r += sample[0]; g += sample[1]; b += sample[2]
            }
            val i = py * w + px
            rgb[i] = r / (ss * ss)
            rgb[w * h + i] = g / (ss * ss)
            rgb[2 * w * h + i] = b / (ss * ss)
        }

        if (shot.blur > 0) for (c in 0 until 3) boxBlur(rgb, c * w * h, w, h, shot.blur)

        val rnd = Random(shot.seed)
        val out = IntArray(w * h)
        val glareR = shot.glare * w
        for (py in 0 until h) for (px in 0 until w) {
            val i = py * w + px
            val light = shot.exposure * (1 + shot.gradient * (px.toDouble() / w - 0.5) + 0.5 * shot.gradient * (py.toDouble() / h - 0.5))
            var wash = 0.0
            if (glareR > 0) {
                val gx = px - shot.glareAtX * w
                val gy = py - shot.glareAtY * h
                wash = 330.0 * exp(-(gx * gx + gy * gy) / (2 * glareR * glareR))
            }
            var argb = 0xFF shl 24
            for (c in 0 until 3) {
                val v = rgb[c * w * h + i] * light * shot.whiteBalance[c] + wash + rnd.nextGaussian() * shot.noise
                argb = argb or (v.toInt().coerceIn(0, 255) shl (16 - 8 * c))
            }
            out[i] = argb
        }
        if (shot.chromaSubsample) subsampleChroma(out, w, h)
        return PixelImage(w, h, out)
    }

    private fun beadColour(x: Double, y: Double, shot: Shot, out: FloatArray) {
        out[0] = 26f; out[1] = 26f; out[2] = 30f
        if (x < 0 || y < 0 || x > beads.windowW || y > beads.windowH) {
            out[0] = 45f; out[1] = 45f; out[2] = 50f     // the wall of the window opening
            return
        }
        val gx0 = (beads.windowW - beads.cols * beads.pitch) / 2
        val gy0 = (beads.windowH - beads.rows * beads.pitch) / 2
        val c0 = floor((x - gx0) / beads.pitch).toInt()
        val r0 = floor((y - gy0) / beads.pitch).toInt()
        for (r in max(0, r0 - 1)..min(beads.rows - 1, r0 + 1)) for (c in max(0, c0 - 1)..min(beads.cols - 1, c0 + 1)) {
            val i = r * beads.cols + c
            val dx = (x - beads.x[i]) / beads.radius
            val dy = (y - beads.y[i]) / beads.radius
            val d2 = dx * dx + dy * dy
            if (d2 > 1) continue
            val shade = 0.62 + 0.38 * sqrt(1 - d2)
            val hx = dx - shot.lightX
            val hy = dy - shot.lightY
            val shine = 150.0 * exp(-(hx * hx + hy * hy) / (2 * 0.16 * 0.16))
            val rgb = beads.colour[i]
            out[0] = (((rgb shr 16) and 0xFF) * shade + shine).toFloat()
            out[1] = (((rgb shr 8) and 0xFF) * shade + shine).toFloat()
            out[2] = ((rgb and 0xFF) * shade + shine).toFloat()
            return
        }
    }

    private fun surfaceColour(x: Double, y: Double, out: FloatArray) {
        for ((k, m) in markCentres.withIndex()) {
            val dx = kotlin.math.abs(x - m.first)
            val dy = kotlin.math.abs(y - m.second)
            val d = max(dx, dy)
            if (d > patchHalf) continue
            val dark = k !in hiddenMarks && (d <= 1.5 * unit || (d > 2.5 * unit && d <= 3.5 * unit))
            val v = if (dark) 22f else 236f
            out[0] = v; out[1] = v; out[2] = v
            return
        }
        val margin = 22.0
        if (x > -margin && x < beads.windowW + margin && y > -margin && y < beads.windowH + margin) {
            out[0] = 58f; out[1] = 60f; out[2] = 66f       // the case
        } else {
            // A desk with a bit of grain so the background is not perfectly flat.
            val grain = (10 * sin(x * 0.9) * sin(y * 0.23 + x * 0.05)).toFloat()
            out[0] = 150f + grain; out[1] = 118f + grain; out[2] = 84f + grain
        }
    }

    companion object {
        private fun boxBlur(v: FloatArray, off: Int, w: Int, h: Int, r: Int) {
            val tmp = FloatArray(w * h)
            for (y in 0 until h) for (x in 0 until w) {
                var s = 0f
                for (k in -r..r) s += v[off + y * w + (x + k).coerceIn(0, w - 1)]
                tmp[y * w + x] = s / (2 * r + 1)
            }
            for (y in 0 until h) for (x in 0 until w) {
                var s = 0f
                for (k in -r..r) s += tmp[(y + k).coerceIn(0, h - 1) * w + x]
                v[off + y * w + x] = s / (2 * r + 1)
            }
        }

        /** Keeps full-resolution brightness but shares one colour value across
         *  each 2x2 block, as JPEG's usual 4:2:0 mode does. */
        private fun subsampleChroma(px: IntArray, w: Int, h: Int) {
            for (by in 0 until h / 2) for (bx in 0 until w / 2) {
                var cb = 0.0
                var cr = 0.0
                val ys = DoubleArray(4)
                for (k in 0 until 4) {
                    val p = px[(by * 2 + k / 2) * w + bx * 2 + k % 2]
                    val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
                    ys[k] = 0.299 * r + 0.587 * g + 0.114 * b
                    cb += -0.168736 * r - 0.331264 * g + 0.5 * b
                    cr += 0.5 * r - 0.418688 * g - 0.081312 * b
                }
                cb /= 4; cr /= 4
                for (k in 0 until 4) {
                    val r = (ys[k] + 1.402 * cr).toInt().coerceIn(0, 255)
                    val g = (ys[k] - 0.344136 * cb - 0.714136 * cr).toInt().coerceIn(0, 255)
                    val b = (ys[k] + 1.772 * cb).toInt().coerceIn(0, 255)
                    px[(by * 2 + k / 2) * w + bx * 2 + k % 2] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }

        /** Writes [img] as a binary PPM into the folder named by SEAL_DEBUG_DIR, if set. */
        fun dump(name: String, img: PixelImage) {
            val dir = System.getenv("SEAL_DEBUG_DIR") ?: return
            File(dir).mkdirs()
            File(dir, "$name.ppm").outputStream().buffered().use { out ->
                out.write("P6\n${img.width} ${img.height}\n255\n".toByteArray())
                for (p in img.pixels) {
                    out.write((p shr 16) and 0xFF)
                    out.write((p shr 8) and 0xFF)
                    out.write(p and 0xFF)
                }
            }
        }
    }
}
