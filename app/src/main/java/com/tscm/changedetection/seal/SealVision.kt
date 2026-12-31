package com.tscm.changedetection.seal

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/*
 * Image maths for seal mode.
 *
 * A seal is a window of loose coloured beads with a printed corner mark at each
 * of its four corners. The reference photo and every later check photo are
 * pulled into the same square "canonical" frame using those marks, then compared
 * cell by cell.
 *
 * Everything here works on plain arrays - no Android types - so the whole
 * pipeline runs in JVM unit tests with synthetic photos.
 */

/** ARGB pixels, row-major. */
class PixelImage(val width: Int, val height: Int, val pixels: IntArray) {
    init {
        require(width > 0 && height > 0) { "empty image" }
        require(pixels.size == width * height) { "pixel count does not match size" }
    }
}

data class Pt(val x: Double, val y: Double)

// ── Corner marks ──────────────────────────────────────────────────────────────

/**
 * Finds the four corner marks in a photo.
 *
 * A mark is a QR-style "finder" pattern: a solid dark square inside a light ring
 * inside a dark ring (7 : 5 : 3 units across), on a light patch at least one unit
 * wider than the mark. Concentric circles in the same proportions work too.
 * That nested shape is what makes it easy to tell from a bead: the detector looks
 * for a solid dark blob whose centre coincides with the centre of a separate dark
 * ring around it.
 */
object MarkerFinder {

    enum class Problem {
        /** Fewer than four marks were recognised. */
        TOO_FEW_MARKS,
        /** Four or more blobs looked like marks but they do not form a sensible quadrilateral. */
        BAD_GEOMETRY,
        /** The marks are too close together in the photo to compare bead-level detail. */
        TOO_FAR_AWAY,
    }

    sealed class Result {
        /** Mark centres in photo pixel coordinates, clockwise as seen in the photo,
         *  starting from the one nearest the photo's top-left corner. */
        data class Found(val corners: List<Pt>) : Result()

        data class NotFound(val problem: Problem, val marksSeen: Int) : Result()
    }

    private const val WORK_MAX = 960
    private const val MIN_SIDE_PX = 160.0
    private const val MIN_MARK_FRACTION = 0.018

    private class Candidate(val x: Double, val y: Double, val size: Double)

    fun find(img: PixelImage): Result {
        // Work on a grey copy no bigger than WORK_MAX on the long side. Marks are
        // coarse features; full resolution only costs time here.
        val f = max(1, ceil(max(img.width, img.height) / WORK_MAX.toDouble()).toInt())
        val gw = img.width / f
        val gh = img.height / f
        if (gw < 32 || gh < 32) return Result.NotFound(Problem.TOO_FEW_MARKS, 0)

        val gray = shrinkToGray(img, f, gw, gh)
        val dark = adaptiveThreshold(gray, gw, gh)
        val everything = findBullseyes(dark, gw, gh)
        // A mark has to be big enough in the frame to be told from a bead that
        // happens to look nested. Four or more tiny ones means the seal is
        // there but far away; otherwise marks are simply missing.
        val minSize = MIN_MARK_FRACTION * max(gw, gh)
        val candidates = everything.filter { it.size >= minSize }
        if (candidates.size < 4) {
            return if (everything.size >= 4) Result.NotFound(Problem.TOO_FAR_AWAY, candidates.size)
            else Result.NotFound(Problem.TOO_FEW_MARKS, candidates.size)
        }

        // Real marks are the biggest bullseye shapes in view. Anything much
        // smaller than the largest is a bead that happens to look nested.
        val biggest = candidates.maxOf { it.size }
        val plausible = candidates.filter { it.size >= 0.45 * biggest }
            .sortedByDescending { it.size }
            .take(12)
        if (plausible.size < 4) return Result.NotFound(Problem.TOO_FEW_MARKS, plausible.size)

        val quad = bestQuad(plausible)
            ?: return Result.NotFound(Problem.BAD_GEOMETRY, plausible.size)

        // Back to photo pixel coordinates (pixel centres at integer positions).
        val corners = quad.map { Pt((it.x + 0.5) * f - 0.5, (it.y + 0.5) * f - 0.5) }
        if (meanSide(corners) < MIN_SIDE_PX) {
            return Result.NotFound(Problem.TOO_FAR_AWAY, 4)
        }
        return Result.Found(corners)
    }

    private fun shrinkToGray(img: PixelImage, f: Int, gw: Int, gh: Int): IntArray {
        val out = IntArray(gw * gh)
        val src = img.pixels
        val area = f * f
        for (gy in 0 until gh) {
            for (gx in 0 until gw) {
                var sum = 0
                for (dy in 0 until f) {
                    var i = (gy * f + dy) * img.width + gx * f
                    for (dx in 0 until f) {
                        val p = src[i++]
                        sum += (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
                    }
                }
                out[gy * gw + gx] = sum / area
            }
        }
        return out
    }

    /** Marks a pixel dark when it is clearly below the average of its neighbourhood.
     *  A local average copes with shadows and uneven lighting where one global
     *  cut-off would not. */
    private fun adaptiveThreshold(gray: IntArray, gw: Int, gh: Int): BooleanArray {
        val iw = gw + 1
        val integral = IntArray(iw * (gh + 1))
        for (y in 0 until gh) {
            var row = 0
            for (x in 0 until gw) {
                row += gray[y * gw + x]
                integral[(y + 1) * iw + x + 1] = integral[y * iw + x + 1] + row
            }
        }
        // The window has to be wider than a mark's solid centre, or the middle
        // of that centre would be compared only against itself.
        val r = max(12, min(gw, gh) / 10)
        val dark = BooleanArray(gw * gh)
        for (y in 0 until gh) {
            val y0 = max(0, y - r)
            val y1 = min(gh, y + r + 1)
            for (x in 0 until gw) {
                val x0 = max(0, x - r)
                val x1 = min(gw, x + r + 1)
                val sum = integral[y1 * iw + x1] - integral[y0 * iw + x1] -
                    integral[y1 * iw + x0] + integral[y0 * iw + x0]
                val mean = sum / ((x1 - x0) * (y1 - y0))
                dark[y * gw + x] = gray[y * gw + x] * 100 < mean * 78 - 400
            }
        }
        return dark
    }

    private fun findBullseyes(dark: BooleanArray, gw: Int, gh: Int): List<Candidate> {
        // Label connected dark regions (8-connected) and keep their extents.
        val label = IntArray(gw * gh)
        var area = IntArray(256)
        var minX = IntArray(256); var maxX = IntArray(256)
        var minY = IntArray(256); var maxY = IntArray(256)
        var sumX = LongArray(256); var sumY = LongArray(256)
        var count = 0
        val stack = IntArray(gw * gh)

        for (start in dark.indices) {
            if (!dark[start] || label[start] != 0) continue
            count++
            if (count >= area.size) {
                val n = area.size * 2
                area = area.copyOf(n)
                minX = minX.copyOf(n); maxX = maxX.copyOf(n)
                minY = minY.copyOf(n); maxY = maxY.copyOf(n)
                sumX = sumX.copyOf(n); sumY = sumY.copyOf(n)
            }
            var a = 0
            var x0 = gw; var x1 = -1; var y0 = gh; var y1 = -1
            var sx = 0L; var sy = 0L
            var top = 0
            stack[top++] = start
            label[start] = count
            while (top > 0) {
                val i = stack[--top]
                val x = i % gw
                val y = i / gw
                a++
                sx += x; sy += y
                if (x < x0) x0 = x
                if (x > x1) x1 = x
                if (y < y0) y0 = y
                if (y > y1) y1 = y
                for (ny in max(0, y - 1)..min(gh - 1, y + 1)) {
                    for (nx in max(0, x - 1)..min(gw - 1, x + 1)) {
                        val j = ny * gw + nx
                        if (dark[j] && label[j] == 0) {
                            label[j] = count
                            stack[top++] = j
                        }
                    }
                }
            }
            area[count] = a
            minX[count] = x0; maxX[count] = x1
            minY[count] = y0; maxY[count] = y1
            sumX[count] = sx; sumY[count] = sy
        }

        val out = ArrayList<Candidate>()
        for (a in 1..count) {
            // The solid centre of a mark.
            if (area[a] < 9) continue
            val aw = maxX[a] - minX[a] + 1
            val ah = maxY[a] - minY[a] + 1
            if (aw < 3 || ah < 3 || aw > 3 * ah || ah > 3 * aw) continue
            if (area[a] < 0.4 * aw * ah) continue
            val acx = sumX[a].toDouble() / area[a]
            val acy = sumY[a].toDouble() / area[a]
            val ix = acx.roundToInt()
            val iy = acy.roundToInt()
            if (label[iy * gw + ix] != a) continue

            // Walking out from the centre in all four directions must cross a
            // light gap and then land on one and the same dark ring.
            val reach = 2 * max(aw, ah) + 4
            val b = ringBeyond(label, gw, gh, ix, iy, a, 1, 0, reach)
            if (b <= 0) continue
            if (ringBeyond(label, gw, gh, ix, iy, a, -1, 0, reach) != b) continue
            if (ringBeyond(label, gw, gh, ix, iy, a, 0, 1, reach) != b) continue
            if (ringBeyond(label, gw, gh, ix, iy, a, 0, -1, reach) != b) continue

            val bw = maxX[b] - minX[b] + 1
            val bh = maxY[b] - minY[b] + 1
            if (minX[b] >= minX[a] || maxX[b] <= maxX[a]) continue
            if (minY[b] >= minY[a] || maxY[b] <= maxY[a]) continue
            // Ideal ratios are 7:3 across and 24:9 by area; the tolerances allow
            // for blur, tilt and a mark rotated 45 degrees in the photo.
            val wr = bw.toDouble() / aw
            val hr = bh.toDouble() / ah
            if (wr < 1.5 || wr > 3.6 || hr < 1.5 || hr > 3.6) continue
            val ar = area[b].toDouble() / area[a]
            if (ar < 1.2 || ar > 5.5) continue
            val fill = (area[a] + area[b]).toDouble() / (bw * bh)
            if (fill < 0.22 || fill > 0.9) continue
            val bcx = sumX[b].toDouble() / area[b]
            val bcy = sumY[b].toDouble() / area[b]
            if (hypot(bcx - acx, bcy - acy) > 0.18 * min(bw, bh)) continue

            val total = (area[a] + area[b]).toDouble()
            out += Candidate(
                x = (sumX[a] + sumX[b]) / total,
                y = (sumY[a] + sumY[b]) / total,
                size = sqrt((bw * bh).toDouble())
            )
        }
        return out
    }

    /** Steps from (x, y) through region [inner], then through light pixels, and
     *  returns the label of the dark region reached, or 0 if there is none in reach. */
    private fun ringBeyond(
        label: IntArray, gw: Int, gh: Int,
        x: Int, y: Int, inner: Int, dx: Int, dy: Int, reach: Int
    ): Int {
        var cx = x
        var cy = y
        var steps = 0
        while (cx in 0 until gw && cy in 0 until gh && label[cy * gw + cx] == inner) {
            cx += dx; cy += dy
            if (++steps > reach) return 0
        }
        var gap = 0
        while (cx in 0 until gw && cy in 0 until gh && label[cy * gw + cx] == 0) {
            cx += dx; cy += dy; gap++
            if (++steps > reach) return 0
        }
        if (gap == 0 || cx !in 0 until gw || cy !in 0 until gh) return 0
        return label[cy * gw + cx]
    }

    /** Of all ways to pick four candidates, the convex quadrilateral with the
     *  largest area: the real marks sit at the outside corners of everything else. */
    private fun bestQuad(c: List<Candidate>): List<Candidate>? {
        var best: List<Candidate>? = null
        var bestArea = 0.0
        val n = c.size
        for (i in 0 until n - 3) for (j in i + 1 until n - 2) for (k in j + 1 until n - 1) for (l in k + 1 until n) {
            val four = listOf(c[i], c[j], c[k], c[l])
            val sizes = four.map { it.size }
            if (sizes.max() > 2.2 * sizes.min()) continue
            val ordered = clockwise(four)
            if (!isConvex(ordered)) continue
            val area = quadArea(ordered)
            // Marks must be well apart: at least three mark-widths between centres.
            val meanSize = sizes.average()
            if (area < 9 * meanSize * meanSize) continue
            if (area > bestArea) {
                bestArea = area
                best = ordered
            }
        }
        return best
    }

    private fun clockwise(four: List<Candidate>): List<Candidate> {
        val cx = four.sumOf { it.x } / 4
        val cy = four.sumOf { it.y } / 4
        // With y pointing down, increasing atan2 runs clockwise on screen.
        val sorted = four.sortedBy { atan2(it.y - cy, it.x - cx) }
        val first = sorted.indices.minByOrNull { sorted[it].x + sorted[it].y } ?: 0
        return List(4) { sorted[(first + it) % 4] }
    }

    private fun isConvex(q: List<Candidate>): Boolean {
        var sign = 0
        for (i in 0 until 4) {
            val a = q[i]; val b = q[(i + 1) % 4]; val c = q[(i + 2) % 4]
            val cross = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
            val s = if (cross > 0) 1 else if (cross < 0) -1 else 0
            if (s == 0) return false
            if (sign == 0) sign = s else if (s != sign) return false
        }
        return true
    }

    private fun quadArea(q: List<Candidate>): Double {
        var sum = 0.0
        for (i in 0 until 4) {
            val a = q[i]; val b = q[(i + 1) % 4]
            sum += a.x * b.y - b.x * a.y
        }
        return abs(sum) / 2
    }
}

/** Mean edge length of the quadrilateral, in the units of its corners. */
fun meanSide(corners: List<Pt>): Double {
    var sum = 0.0
    for (i in 0 until 4) {
        val a = corners[i]; val b = corners[(i + 1) % 4]
        sum += hypot(b.x - a.x, b.y - a.y)
    }
    return sum / 4
}

/** Rough width : height of the marked rectangle as photographed. Only used to
 *  show the square canonical image at a natural shape. */
fun apparentAspect(corners: List<Pt>): Double {
    fun d(i: Int, j: Int) = hypot(corners[j].x - corners[i].x, corners[j].y - corners[i].y)
    val w = d(0, 1) + d(3, 2)
    val h = d(1, 2) + d(0, 3)
    return if (h > 0) (w / h).coerceIn(0.25, 4.0) else 1.0
}

// ── Canonical frame ───────────────────────────────────────────────────────────

/**
 * Projective map from the unit square onto a quadrilateral
 * (corner order (0,0), (1,0), (1,1), (0,1)).
 */
class SquareToQuad(q: List<Pt>) {
    private val a: Double; private val b: Double; private val c: Double
    private val d: Double; private val e: Double; private val f: Double
    private val g: Double; private val h: Double

    init {
        require(q.size == 4)
        val (p0, p1, p2, p3) = q
        val sx = p0.x - p1.x + p2.x - p3.x
        val sy = p0.y - p1.y + p2.y - p3.y
        val dx1 = p1.x - p2.x; val dy1 = p1.y - p2.y
        val dx2 = p3.x - p2.x; val dy2 = p3.y - p2.y
        val det = dx1 * dy2 - dy1 * dx2
        if (abs(det) < 1e-12) {
            g = 0.0; h = 0.0
        } else {
            g = (sx * dy2 - dx2 * sy) / det
            h = (dx1 * sy - sx * dy1) / det
        }
        a = p1.x - p0.x + g * p1.x
        b = p3.x - p0.x + h * p3.x
        c = p0.x
        d = p1.y - p0.y + g * p1.y
        e = p3.y - p0.y + h * p3.y
        f = p0.y
    }

    fun x(u: Double, v: Double) = (a * u + b * v + c) / (g * u + h * v + 1)
    fun y(u: Double, v: Double) = (d * u + e * v + f) / (g * u + h * v + 1)
}

object SealFrame {
    /** Side of the square canonical image, in pixels. */
    const val CANON = 640

    /**
     * Pulls the quadrilateral spanned by the four mark centres into a
     * [CANON] x [CANON] image. Corner i of the list lands on corner i of the
     * square, clockwise from top-left.
     */
    fun rectify(img: PixelImage, corners: List<Pt>, size: Int = CANON): PixelImage {
        // Average the photo down first so each canonical pixel is fed by all the
        // photo pixels under it, not one arbitrary sample.
        val f = max(1, floor(meanSide(corners) / size).toInt())
        val src = if (f > 1) boxShrink(img, f) else img
        val sw = src.width
        val sh = src.height
        val sp = src.pixels
        val map = SquareToQuad(corners)
        val out = IntArray(size * size)
        for (cy in 0 until size) {
            val v = (cy + 0.5) / size
            for (cx in 0 until size) {
                val u = (cx + 0.5) / size
                val fx = ((map.x(u, v) + 0.5) / f - 0.5).coerceIn(0.0, sw - 1.0)
                val fy = ((map.y(u, v) + 0.5) / f - 0.5).coerceIn(0.0, sh - 1.0)
                val x0 = min(fx.toInt(), sw - 2).coerceAtLeast(0)
                val y0 = min(fy.toInt(), sh - 2).coerceAtLeast(0)
                val x1 = min(x0 + 1, sw - 1)
                val y1 = min(y0 + 1, sh - 1)
                val tx = fx - x0
                val ty = fy - y0
                val p00 = sp[y0 * sw + x0]; val p10 = sp[y0 * sw + x1]
                val p01 = sp[y1 * sw + x0]; val p11 = sp[y1 * sw + x1]
                var argb = 0xFF shl 24
                for (shift in intArrayOf(16, 8, 0)) {
                    val top = ((p00 shr shift) and 0xFF) * (1 - tx) + ((p10 shr shift) and 0xFF) * tx
                    val bot = ((p01 shr shift) and 0xFF) * (1 - tx) + ((p11 shr shift) and 0xFF) * tx
                    argb = argb or ((top * (1 - ty) + bot * ty).roundToInt().coerceIn(0, 255) shl shift)
                }
                out[cy * size + cx] = argb
            }
        }
        return PixelImage(size, size, out)
    }

    private fun boxShrink(img: PixelImage, f: Int): PixelImage {
        val w = img.width / f
        val h = img.height / f
        val out = IntArray(w * h)
        val src = img.pixels
        val area = f * f
        for (y in 0 until h) {
            for (x in 0 until w) {
                var r = 0; var g = 0; var b = 0
                for (dy in 0 until f) {
                    var i = (y * f + dy) * img.width + x * f
                    for (dx in 0 until f) {
                        val p = src[i++]
                        r += (p shr 16) and 0xFF
                        g += (p shr 8) and 0xFF
                        b += p and 0xFF
                    }
                }
                out[y * w + x] = (0xFF shl 24) or ((r / area) shl 16) or ((g / area) shl 8) or (b / area)
            }
        }
        return PixelImage(w, h, out)
    }

    /** Rotates a square image clockwise by [quarterTurns] x 90 degrees. */
    fun rotate(img: PixelImage, quarterTurns: Int): PixelImage {
        val k = ((quarterTurns % 4) + 4) % 4
        if (k == 0) return img
        val n = img.width
        require(img.height == n) { "only square images rotate in place" }
        val out = IntArray(n * n)
        for (y in 0 until n) for (x in 0 until n) {
            out[y * n + x] = img.pixels[rotatedSource(x, y, n, k)]
        }
        return PixelImage(n, n, out)
    }

    /** Index in the unrotated n x n image of the pixel that lands at (x, y)
     *  after [k] clockwise quarter turns. */
    internal fun rotatedSource(x: Int, y: Int, n: Int, k: Int): Int = when (k) {
        1 -> (n - 1 - x) * n + y
        2 -> (n - 1 - y) * n + (n - 1 - x)
        3 -> x * n + (n - 1 - y)
        else -> y * n + x
    }
}

// ── Comparison ────────────────────────────────────────────────────────────────

enum class Verdict {
    /** Every cell that could be compared matches the reference. */
    INTACT,
    /** A few isolated cells differ. Could be one moved bead, could be a glint. */
    SUSPECT,
    /** The pattern has changed. */
    CHANGED,
    /** Too much of the check photo is washed out by glare to give an answer. */
    RETAKE_GLARE,
    /** The check photo is too blurred to trust the differences found. */
    RETAKE_BLUR,
}

class Comparison(
    /** Cells per side. */
    val grid: Int,
    /** Clockwise quarter turns applied to the check image to line it up. */
    val rotation: Int,
    /** The check image after that rotation - the one the cell flags refer to. */
    val aligned: PixelImage,
    /** Per cell: difference from the reference divided by the change threshold,
     *  so anything above 1 counts as changed. */
    val score: FloatArray,
    val changed: BooleanArray,
    val unreadable: BooleanArray,
    val changedCells: Int,
    val unreadableCells: Int,
    val largestCluster: Int,
    /** Difference above which a cell counts as changed (diagnostic). */
    val threshold: Double,
    /** Typical difference between two unrelated bead cells in this pair of photos (diagnostic). */
    val typicalDifference: Double,
    /** Check-photo sharpness relative to the reference (1.0 = equally sharp). */
    val sharpness: Double,
    val verdict: Verdict,
) {
    val comparedCells: Int get() = grid * grid - unreadableCells
}

object SealCompare {
    /** Cell edge in canonical pixels. */
    const val CELL = 16

    // A cell is "changed" when it differs from the reference by more than this
    // fraction of how much two unrelated cells of the same photo pair differ.
    // Measuring against the pair itself keeps the cut-off meaningful whether the
    // beads are vivid or pastel.
    private const val CHANGE_FRACTION = 0.45
    // ...but never below this (mean absolute difference per channel on a 0-255
    // scale), so sensor noise on a nearly uniform seal is not called a change.
    private const val CHANGE_FLOOR = 10.0
    private const val LUMA_WEIGHT = 0.35f

    private const val GLARE_LEVEL = 248
    private const val PALE_LEVEL = 190
    private const val GLARE_CELL_FRACTION = 0.3
    private const val GLARE_RETAKE_FRACTION = 0.08
    // Below this sharpness (relative to the reference) differences are not trusted at all...
    private const val BLUR_RETAKE_RATIO = 0.5
    // ...and below this a handful of isolated differences is put down to the soft photo.
    private const val SOFT_RATIO = 0.8

    private const val BLOCKS = 5          // regional alignment grid
    private const val REGION_SEARCH = 4   // +/- quarter-res pixels (16 canonical px)
    private const val CELL_SEARCH = 4     // +/- canonical px around the regional shift

    fun compare(reference: PixelImage, check: PixelImage): Comparison {
        val n = reference.width
        require(reference.height == n && check.width == n && check.height == n) {
            "both images must be the same square canonical size"
        }
        require(n % CELL == 0) { "canonical size must be a multiple of the cell size" }
        val grid = n / CELL

        val ref = prepare(reference)
        // The marks carry no "this way up", so the check photo may be turned
        // relative to the reference. Try all four ways and keep the best.
        val asShot = prepare(check)
        val rotation = bestRotation(ref, asShot, n)
        val aligned = SealFrame.rotate(check, rotation)
        val chk = if (rotation == 0) asShot else prepare(aligned)
        matchColourBalance(ref, chk)
        toOpponent(ref)
        toOpponent(chk)
        // The check image turned half way round: lines beads up with unrelated
        // beads, while the frame and the marks still land on frame and marks.
        val unrelatedChk = halfTurn(chk, n)

        val regional = regionalShifts(ref, chk, n)

        val cells = grid * grid
        val dist = DoubleArray(cells)
        val decoy = DoubleArray(cells)
        for (gy in 0 until grid) for (gx in 0 until grid) {
            val i = gy * grid + gx
            val (sx, sy) = regional.at(gx * CELL + CELL / 2, gy * CELL + CELL / 2)
            dist[i] = cellDistance(ref, chk, n, gx * CELL, gy * CELL, gx * CELL + sx, gy * CELL + sy)
            // Same measurement against the wrong beads: what "these two do not
            // match" looks like for this pair of photos.
            decoy[i] = cellDistance(ref, unrelatedChk, n, gx * CELL, gy * CELL, gx * CELL, gy * CELL)
        }
        // Typical difference between two unrelated bead cells. Cells that match
        // even against the wrong beads are blank frame and say nothing about it.
        val lively = decoy.filter { it > CHANGE_FLOOR }.toDoubleArray()
        val unrelated = if (lively.size >= 16) percentile(lively, 0.5) else 0.0
        val threshold = max(CHANGE_FRACTION * unrelated, CHANGE_FLOOR)

        val refBlown = brightFractions(reference, grid, GLARE_LEVEL)
        val chkBlown = brightFractions(aligned, grid, GLARE_LEVEL)
        val refPale = brightFractions(reference, grid, PALE_LEVEL)
        val chkPale = brightFractions(aligned, grid, PALE_LEVEL)

        val score = FloatArray(cells)
        val changed = BooleanArray(cells)
        val unreadable = BooleanArray(cells)
        var changedCount = 0
        var unreadableCount = 0
        var glareInCheck = 0
        for (i in 0 until cells) {
            score[i] = (dist[i] / threshold).toFloat()
            // Washed out to pure white in one photo where the other shows
            // something that is not white: nothing to compare. A white bead or
            // the white of a mark is pale in both, and is compared as usual.
            val glareInChk = chkBlown[i] - refPale[i] > GLARE_CELL_FRACTION
            val glareInRef = refBlown[i] - chkPale[i] > GLARE_CELL_FRACTION
            if (glareInChk || glareInRef) {
                unreadable[i] = true
                unreadableCount++
                if (glareInChk) glareInCheck++
                continue
            }
            if (dist[i] > threshold) {
                changed[i] = true
                changedCount++
            }
        }

        val refSharp = sharpness(reference)
        val sharp = if (refSharp > 0) sharpness(aligned) / refSharp else 1.0
        val cluster = largestCluster(changed, grid)

        val clearlyChanged = cluster >= 3 || changedCount >= max(4.0, 0.015 * cells)
        val verdict = when {
            glareInCheck > GLARE_RETAKE_FRACTION * cells -> Verdict.RETAKE_GLARE
            changedCount == 0 -> Verdict.INTACT
            sharp < BLUR_RETAKE_RATIO -> Verdict.RETAKE_BLUR
            clearlyChanged -> Verdict.CHANGED
            sharp < SOFT_RATIO -> Verdict.RETAKE_BLUR
            else -> Verdict.SUSPECT
        }

        return Comparison(
            grid = grid,
            rotation = rotation,
            aligned = aligned,
            score = score,
            changed = changed,
            unreadable = unreadable,
            changedCells = changedCount,
            unreadableCells = unreadableCount,
            largestCluster = cluster,
            threshold = threshold,
            typicalDifference = unrelated,
            sharpness = sharp,
            verdict = verdict,
        )
    }

    /**
     * Returns three float planes (R, G, B; each n*n) with lighting taken out:
     * every pixel is divided by the average brightness of its wide neighbourhood,
     * then lightly blurred. The same beads are under the glass before and after,
     * so that neighbourhood average is a property of the light, not the pattern.
     */
    private fun prepare(img: PixelImage): FloatArray {
        val n = img.width
        val count = n * n
        val planes = FloatArray(3 * count)
        val luma = DoubleArray(count)
        for (i in 0 until count) {
            val p = img.pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            planes[i] = r.toFloat()
            planes[count + i] = g.toFloat()
            planes[2 * count + i] = b.toFloat()
            luma[i] = 0.299 * r + 0.587 * g + 0.114 * b
        }
        val iw = n + 1
        val integral = DoubleArray(iw * iw)
        for (y in 0 until n) {
            var row = 0.0
            for (x in 0 until n) {
                row += luma[y * n + x]
                integral[(y + 1) * iw + x + 1] = integral[y * iw + x + 1] + row
            }
        }
        val r = n / 8
        for (y in 0 until n) {
            val y0 = max(0, y - r)
            val y1 = min(n, y + r + 1)
            for (x in 0 until n) {
                val x0 = max(0, x - r)
                val x1 = min(n, x + r + 1)
                val sum = integral[y1 * iw + x1] - integral[y0 * iw + x1] -
                    integral[y1 * iw + x0] + integral[y0 * iw + x0]
                val mean = sum / ((x1 - x0) * (y1 - y0))
                val gain = (128.0 / max(mean, 6.0)).toFloat()
                val i = y * n + x
                planes[i] *= gain
                planes[count + i] *= gain
                planes[2 * count + i] *= gain
            }
        }
        val tmp = FloatArray(count)
        for (c in 0 until 3) {
            smooth(planes, c * count, n, tmp)
            smooth(planes, c * count, n, tmp)
        }
        return planes
    }

    /**
     * Re-expresses R, G, B planes as brightness plus two colour-difference
     * planes, with brightness turned down. Which bead is where is mostly a
     * matter of colour; brightness is what shading, shadows and the shiny spot
     * on a glossy bead change from one photo to the next.
     */
    private fun toOpponent(planes: FloatArray) {
        val count = planes.size / 3
        for (i in 0 until count) {
            val r = planes[i]
            val g = planes[count + i]
            val b = planes[2 * count + i]
            planes[i] = LUMA_WEIGHT * (r + g + b) / 3f
            planes[count + i] = r - g
            planes[2 * count + i] = (r + g) / 2f - b
        }
    }

    /** One pass of a separable [1 2 1] / 4 blur over the plane at [offset]. */
    private fun smooth(planes: FloatArray, offset: Int, n: Int, tmp: FloatArray) {
        for (y in 0 until n) {
            val row = offset + y * n
            for (x in 0 until n) {
                val l = planes[row + max(0, x - 1)]
                val r = planes[row + min(n - 1, x + 1)]
                tmp[y * n + x] = (l + 2 * planes[row + x] + r) * 0.25f
            }
        }
        for (y in 0 until n) {
            val up = max(0, y - 1) * n
            val down = min(n - 1, y + 1) * n
            for (x in 0 until n) {
                planes[offset + y * n + x] = (tmp[up + x] + 2 * tmp[y * n + x] + tmp[down + x]) * 0.25f
            }
        }
    }

    /** Scales the check planes so each colour channel averages the same as the
     *  reference: takes out a different white balance between the two photos. */
    private fun matchColourBalance(ref: FloatArray, chk: FloatArray) {
        val count = ref.size / 3
        for (c in 0 until 3) {
            var rs = 0.0
            var cs = 0.0
            for (i in c * count until (c + 1) * count) {
                rs += ref[i]; cs += chk[i]
            }
            if (cs <= 0) continue
            val gain = (rs / cs).coerceIn(0.6, 1.6).toFloat()
            for (i in c * count until (c + 1) * count) chk[i] *= gain
        }
    }

    private fun halfTurn(planes: FloatArray, n: Int): FloatArray {
        val count = n * n
        val out = FloatArray(planes.size)
        for (c in 0 until 3) for (i in 0 until count) out[c * count + i] = planes[c * count + count - 1 - i]
        return out
    }

    private fun shrinkPlanes(planes: FloatArray, n: Int, f: Int): FloatArray {
        val t = n / f
        val count = n * n
        val out = FloatArray(3 * t * t)
        val area = (f * f).toFloat()
        for (c in 0 until 3) for (ty in 0 until t) for (tx in 0 until t) {
            var sum = 0f
            for (dy in 0 until f) {
                val row = c * count + (ty * f + dy) * n + tx * f
                for (dx in 0 until f) sum += planes[row + dx]
            }
            out[c * t * t + ty * t + tx] = sum / area
        }
        return out
    }

    private fun bestRotation(ref: FloatArray, chk: FloatArray, n: Int): Int {
        val f = 8
        val t = n / f
        val a = shrinkPlanes(ref, n, f)
        val b = shrinkPlanes(chk, n, f)
        var best = 0
        var bestDiff = Double.MAX_VALUE
        for (k in 0 until 4) {
            var diff = 0.0
            for (c in 0 until 3) for (y in 0 until t) for (x in 0 until t) {
                diff += abs(a[c * t * t + y * t + x] - b[c * t * t + SealFrame.rotatedSource(x, y, t, k)])
            }
            if (diff < bestDiff) {
                bestDiff = diff
                best = k
            }
        }
        return best
    }

    /** Whole-pixel offsets, one per block of a coarse grid, saying where each
     *  part of the reference is found in the check image. */
    private class RegionalShifts(val blocks: Int, val blockSize: Int, val dx: IntArray, val dy: IntArray) {
        /** Offset to use at canonical pixel (x, y), blended between block centres. */
        fun at(x: Int, y: Int): Pair<Int, Int> {
            val fx = ((x.toDouble() / blockSize) - 0.5).coerceIn(0.0, blocks - 1.0)
            val fy = ((y.toDouble() / blockSize) - 0.5).coerceIn(0.0, blocks - 1.0)
            val x0 = min(fx.toInt(), blocks - 2).coerceAtLeast(0)
            val y0 = min(fy.toInt(), blocks - 2).coerceAtLeast(0)
            val x1 = min(x0 + 1, blocks - 1)
            val y1 = min(y0 + 1, blocks - 1)
            val tx = fx - x0
            val ty = fy - y0
            fun mix(v: IntArray): Int {
                val top = v[y0 * blocks + x0] * (1 - tx) + v[y0 * blocks + x1] * tx
                val bot = v[y1 * blocks + x0] * (1 - tx) + v[y1 * blocks + x1] * tx
                return (top * (1 - ty) + bot * ty).roundToInt()
            }
            return Pair(mix(dx), mix(dy))
        }
    }

    /**
     * The marks line the two photos up on the surface the marks are printed on.
     * Beads sit a little below that surface, so from a different camera angle
     * they slide sideways by a few pixels - smoothly across the window. Measure
     * that slide on big blocks, where there is no doubt which bead is which, so
     * the per-cell search afterwards only has to cover a pixel or two.
     */
    private fun regionalShifts(ref: FloatArray, chk: FloatArray, n: Int): RegionalShifts {
        val f = 4
        val t = n / f
        val a = shrinkPlanes(ref, n, f)
        val b = shrinkPlanes(chk, n, f)
        val bs = t / BLOCKS
        val dx = IntArray(BLOCKS * BLOCKS)
        val dy = IntArray(BLOCKS * BLOCKS)
        val trusted = BooleanArray(BLOCKS * BLOCKS)
        for (by in 0 until BLOCKS) for (bx in 0 until BLOCKS) {
            var best = Double.MAX_VALUE
            var total = 0.0
            var tries = 0
            var bdx = 0
            var bdy = 0
            for (sy in -REGION_SEARCH..REGION_SEARCH) for (sx in -REGION_SEARCH..REGION_SEARCH) {
                val d = blockDistance(a, b, t, bx * bs, by * bs, bx * bs + sx, by * bs + sy, bs)
                total += d
                tries++
                // Prefer the smaller move on a tie so featureless blocks stay put.
                if (d < best - 1e-9 || (abs(d - best) <= 1e-9 && abs(sx) + abs(sy) < abs(bdx) + abs(bdy))) {
                    best = d
                    bdx = sx
                    bdy = sy
                }
            }
            val i = by * BLOCKS + bx
            dx[i] = bdx * f
            dy[i] = bdy * f
            // A real match stands out against the other offsets tried.
            trusted[i] = best < 0.75 * (total / tries)
        }
        // Blocks with no clear match (blank frame, or a scrambled pattern) take
        // the typical offset of the blocks that had one.
        val goodX = (0 until BLOCKS * BLOCKS).filter { trusted[it] }.map { dx[it] }.sorted()
        val goodY = (0 until BLOCKS * BLOCKS).filter { trusted[it] }.map { dy[it] }.sorted()
        val fillX = if (goodX.isEmpty()) 0 else goodX[goodX.size / 2]
        val fillY = if (goodY.isEmpty()) 0 else goodY[goodY.size / 2]
        for (i in 0 until BLOCKS * BLOCKS) if (!trusted[i]) {
            dx[i] = fillX
            dy[i] = fillY
        }
        return RegionalShifts(BLOCKS, n / BLOCKS, dx, dy)
    }

    /** Mean absolute difference per channel between a [size]-square block of
     *  [a] at (ax, ay) and of [b] at (bx, by). Coordinates outside the image
     *  are clamped to its edge. */
    private fun blockDistance(
        a: FloatArray, b: FloatArray, n: Int,
        ax: Int, ay: Int, bx: Int, by: Int, size: Int
    ): Double {
        val count = n * n
        var sum = 0.0
        for (y in 0 until size) {
            val ra = min(n - 1, max(0, ay + y)) * n
            val rb = min(n - 1, max(0, by + y)) * n
            for (x in 0 until size) {
                val ia = ra + min(n - 1, max(0, ax + x))
                val ib = rb + min(n - 1, max(0, bx + x))
                sum += abs(a[ia] - b[ib]) +
                    abs(a[count + ia] - b[count + ib]) +
                    abs(a[2 * count + ia] - b[2 * count + ib])
            }
        }
        return sum / (size * size * 3)
    }

    /** Smallest [blockDistance] between the reference cell at (rx, ry) and the
     *  check image within [CELL_SEARCH] pixels of (cx, cy). */
    private fun cellDistance(
        ref: FloatArray, chk: FloatArray, n: Int,
        rx: Int, ry: Int, cx: Int, cy: Int
    ): Double {
        var best = Double.MAX_VALUE
        var bx = 0
        var by = 0
        // Coarse pass on every other offset, then the eight neighbours of the winner.
        var sy = -CELL_SEARCH
        while (sy <= CELL_SEARCH) {
            var sx = -CELL_SEARCH
            while (sx <= CELL_SEARCH) {
                val d = blockDistance(ref, chk, n, rx, ry, cx + sx, cy + sy, CELL)
                if (d < best) {
                    best = d; bx = sx; by = sy
                }
                sx += 2
            }
            sy += 2
        }
        for (fy in -1..1) for (fx in -1..1) {
            if (fx == 0 && fy == 0) continue
            val d = blockDistance(ref, chk, n, rx, ry, cx + bx + fx, cy + by + fy, CELL)
            if (d < best) best = d
        }
        return best
    }

    /** Per cell, the fraction of pixels whose darkest channel is at least [level]. */
    private fun brightFractions(img: PixelImage, grid: Int, level: Int): FloatArray {
        val n = img.width
        val out = FloatArray(grid * grid)
        for (gy in 0 until grid) for (gx in 0 until grid) {
            var blown = 0
            for (y in gy * CELL until (gy + 1) * CELL) for (x in gx * CELL until (gx + 1) * CELL) {
                val p = img.pixels[y * n + x]
                if (min((p shr 16) and 0xFF, min((p shr 8) and 0xFF, p and 0xFF)) >= level) blown++
            }
            out[gy * grid + gx] = blown.toFloat() / (CELL * CELL)
        }
        return out
    }

    /** Average edge strength relative to average brightness. */
    private fun sharpness(img: PixelImage): Double {
        val n = img.width
        fun lum(i: Int): Int {
            val p = img.pixels[i]
            return (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
        }
        var edges = 0L
        var light = 0L
        for (y in 0 until n - 1) for (x in 0 until n - 1) {
            val i = y * n + x
            val v = lum(i)
            edges += abs(lum(i + 1) - v) + abs(lum(i + n) - v)
            light += v
        }
        return if (light > 0) edges.toDouble() / light else 0.0
    }

    private fun largestCluster(flags: BooleanArray, grid: Int): Int {
        val seen = BooleanArray(flags.size)
        val stack = IntArray(flags.size)
        var best = 0
        for (start in flags.indices) {
            if (!flags[start] || seen[start]) continue
            var size = 0
            var top = 0
            stack[top++] = start
            seen[start] = true
            while (top > 0) {
                val i = stack[--top]
                size++
                val x = i % grid
                val y = i / grid
                if (x > 0) push(i - 1, flags, seen, stack, top).also { top = it }
                if (x < grid - 1) push(i + 1, flags, seen, stack, top).also { top = it }
                if (y > 0) push(i - grid, flags, seen, stack, top).also { top = it }
                if (y < grid - 1) push(i + grid, flags, seen, stack, top).also { top = it }
            }
            if (size > best) best = size
        }
        return best
    }

    private fun push(i: Int, flags: BooleanArray, seen: BooleanArray, stack: IntArray, top: Int): Int {
        if (!flags[i] || seen[i]) return top
        seen[i] = true
        stack[top] = i
        return top + 1
    }

    private fun percentile(values: DoubleArray, q: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sortedArray()
        return sorted[((sorted.size - 1) * q).roundToInt()]
    }

    /**
     * Copy of the aligned check image with changed cells outlined in red and
     * unreadable ones in amber. Only the outer edge of each group is drawn, and
     * the red outline is drawn one cell out so it rings a changed bead instead
     * of cutting across it - one bead on a phone screen is small enough as it is.
     */
    fun overlay(result: Comparison): PixelImage {
        val n = result.aligned.width
        val grid = result.grid
        val out = result.aligned.pixels.copyOf()
        outline(out, n, grid, result.unreadable, 0xFFFFB300.toInt())
        val ringed = BooleanArray(grid * grid)
        for (gy in 0 until grid) for (gx in 0 until grid) {
            if (!result.changed[gy * grid + gx]) continue
            for (ny in max(0, gy - 1)..min(grid - 1, gy + 1)) for (nx in max(0, gx - 1)..min(grid - 1, gx + 1)) {
                ringed[ny * grid + nx] = true
            }
        }
        outline(out, n, grid, ringed, 0xFFFF1744.toInt())
        return PixelImage(n, n, out)
    }

    private fun outline(px: IntArray, n: Int, grid: Int, flags: BooleanArray, colour: Int) {
        val t = 3 // line thickness
        fun flagged(gx: Int, gy: Int) = gx in 0 until grid && gy in 0 until grid && flags[gy * grid + gx]
        fun fill(x0: Int, y0: Int, x1: Int, y1: Int) {
            for (y in max(0, y0) until min(n, y1)) for (x in max(0, x0) until min(n, x1)) px[y * n + x] = colour
        }
        for (gy in 0 until grid) for (gx in 0 until grid) {
            if (!flags[gy * grid + gx]) continue
            val x0 = gx * CELL; val y0 = gy * CELL
            val x1 = x0 + CELL; val y1 = y0 + CELL
            if (!flagged(gx, gy - 1)) fill(x0, y0, x1, y0 + t)
            if (!flagged(gx, gy + 1)) fill(x0, y1 - t, x1, y1)
            if (!flagged(gx - 1, gy)) fill(x0, y0, x0 + t, y1)
            if (!flagged(gx + 1, gy)) fill(x1 - t, y0, x1, y1)
        }
    }
}
