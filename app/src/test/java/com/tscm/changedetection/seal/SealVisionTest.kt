package com.tscm.changedetection.seal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Random
import kotlin.math.hypot

/**
 * Runs the seal pipeline on rendered photos (see [SyntheticSeal]). These cover
 * the logic - finding the marks, lining two photos up, deciding what changed -
 * not how a particular phone camera or a particular printed case behaves.
 */
class SealVisionTest {

    private val beads = BeadPattern.random(seed = 7)
    private val seal = SyntheticSeal(beads)

    // The enrolment photo and a later one taken from a different hand position
    // under different light.
    private val enrolShot = Shot(tiltX = 4.0, tiltY = -3.0, roll = 2.0, seed = 11)
    private val laterShot = Shot(
        tiltX = -9.0, tiltY = 12.0, roll = -6.0, distance = 285.0, aimX = 6.0, aimY = -4.0,
        exposure = 0.82, whiteBalance = doubleArrayOf(1.06, 1.0, 0.9), gradient = 0.35,
        lightX = 0.1, lightY = -0.35, noise = 3.0, seed = 23,
    )

    private fun corners(photo: PixelImage): List<Pt> = when (val r = MarkerFinder.find(photo)) {
        is MarkerFinder.Result.Found -> r.corners
        is MarkerFinder.Result.NotFound -> {
            fail("marks not found: ${r.problem}, saw ${r.marksSeen}")
            emptyList()
        }
    }

    private fun canonical(photo: PixelImage): PixelImage = SealFrame.rectify(photo, corners(photo))

    private fun compare(name: String, later: SyntheticSeal, shot: Shot = laterShot): Comparison {
        val reference = canonical(seal.render(enrolShot))
        val photo = later.render(shot)
        val result = SealCompare.compare(reference, canonical(photo))
        SyntheticSeal.dump("$name-photo", photo)
        SyntheticSeal.dump("$name-reference", reference)
        SyntheticSeal.dump("$name-result", SealCompare.overlay(result))
        println(
            "$name: ${result.verdict} changed=${result.changedCells} cluster=${result.largestCluster} " +
                "unreadable=${result.unreadableCells} thr=${"%.1f".format(result.threshold)} typical=${"%.1f".format(result.typicalDifference)} " +
                "sharp=${"%.2f".format(result.sharpness)} rot=${result.rotation} " +
                "maxScore=${"%.2f".format(result.score.max())}"
        )
        return result
    }

    /** Canonical-image position of a point on the bead layer, as the enrolment photo saw it. */
    private fun canonicalPosition(x: Double, y: Double): Pt {
        // The canonical frame is the square spanned by the mark centres, so on
        // the seal it is a plain linear stretch of the rectangle between them.
        val c = seal.markCentres
        val u = (x - c[0].first) / (c[1].first - c[0].first)
        val v = (y - c[0].second) / (c[3].second - c[0].second)
        return Pt(u * SealFrame.CANON, v * SealFrame.CANON)
    }

    // ── Finding the marks ─────────────────────────────────────────────────────

    @Test
    fun findsMarkCentresFromManyAngles() {
        val shots = listOf(
            Shot(),
            Shot(tiltX = 18.0, tiltY = -14.0, roll = 9.0),
            Shot(tiltX = -20.0, tiltY = 20.0, roll = -30.0, distance = 300.0),
            Shot(roll = 90.0, tiltY = 10.0, width = 1200, height = 1600),
            Shot(roll = 180.0, tiltX = 8.0, exposure = 0.6, gradient = 0.5),
            Shot(roll = 45.0, distance = 330.0),
            Shot(distance = 420.0, focal = 4200.0, width = 3000, height = 2250, tiltY = 6.0),
        )
        for ((n, shot) in shots.withIndex()) {
            val found = corners(seal.render(shot))
            val truth = seal.markCentresInPhoto(shot)
            for (t in truth) {
                val nearest = found.minOf { hypot(it.x - t.x, it.y - t.y) }
                assertTrue("shot $n: a mark centre is off by $nearest px", nearest < 2.0)
            }
        }
    }

    @Test
    fun cornersAreClockwiseFromTopLeft() {
        val found = corners(seal.render(Shot(tiltX = 5.0)))
        val truth = seal.markCentresInPhoto(Shot(tiltX = 5.0))
        for (i in 0 until 4) {
            assertTrue("corner $i out of order", hypot(found[i].x - truth[i].x, found[i].y - truth[i].y) < 2.0)
        }
    }

    @Test
    fun reportsHowManyMarksItSawWhenOneIsCovered() {
        val covered = SyntheticSeal(beads, hiddenMarks = setOf(2))
        val r = MarkerFinder.find(covered.render(Shot()))
        assertTrue(r is MarkerFinder.Result.NotFound)
        r as MarkerFinder.Result.NotFound
        assertEquals(MarkerFinder.Problem.TOO_FEW_MARKS, r.problem)
        assertEquals(3, r.marksSeen)
    }

    @Test
    fun refusesAPhotoTakenFromTooFarAway() {
        val r = MarkerFinder.find(seal.render(Shot(distance = 2400.0)))
        assertTrue("got $r", r is MarkerFinder.Result.NotFound)
    }

    @Test
    fun aPhotoWithNoSealInItHasNoMarks() {
        val rnd = Random(3)
        val noise = PixelImage(800, 600, IntArray(800 * 600) { (0xFF shl 24) or rnd.nextInt(0x1000000) })
        assertTrue(MarkerFinder.find(noise) is MarkerFinder.Result.NotFound)
        val flat = PixelImage(800, 600, IntArray(800 * 600) { 0xFF808080.toInt() })
        assertTrue(MarkerFinder.find(flat) is MarkerFinder.Result.NotFound)
    }

    // ── Comparing ─────────────────────────────────────────────────────────────

    @Test
    fun sameSealReshotIsIntact() {
        val r = compare("intact", seal)
        assertEquals(Verdict.INTACT, r.verdict)
        assertEquals(0, r.changedCells)
    }

    @Test
    fun sameSealShotUpsideDownAndSidewaysIsIntact() {
        val upsideDown = Shot(roll = 180.0, tiltX = 6.0, tiltY = -5.0, exposure = 1.1, seed = 5)
        val r = compare("upside-down", seal, upsideDown)
        assertEquals(Verdict.INTACT, r.verdict)
        assertEquals(2, r.rotation)

        val sideways = Shot(roll = 90.0, tiltY = 7.0, width = 1200, height = 1600, seed = 6)
        assertEquals(Verdict.INTACT, compare("sideways", seal, sideways).verdict)
    }

    @Test
    fun oneRecolouredBeadIsFlaggedWhereItIs() {
        val i = beads.nearest(52.0, 21.0)
        val colour = beads.colour.copyOf()
        colour[i] = BeadPattern.PALETTE.first { it != colour[i] && it != 0xECEFF1 }
        val r = compare("one-bead", SyntheticSeal(beads.copy(colour = colour)))

        assertTrue("verdict ${r.verdict}", r.verdict == Verdict.SUSPECT || r.verdict == Verdict.CHANGED)
        assertTrue("flagged ${r.changedCells} cells for one bead", r.changedCells in 1..6)
        val marked = SealCompare.overlay(r)
        assertTrue("overlay draws nothing", marked.pixels.count { it == 0xFFFF1744.toInt() } > 100)
        val at = canonicalPosition(beads.x[i], beads.y[i])
        for (cell in r.changed.indices) {
            if (!r.changed[cell]) continue
            val cx = (cell % r.grid + 0.5) * SealCompare.CELL
            val cy = (cell / r.grid + 0.5) * SealCompare.CELL
            assertTrue(
                "a flagged cell at ($cx, $cy) is nowhere near the bead at (${at.x}, ${at.y})",
                hypot(cx - at.x, cy - at.y) < 3 * SealCompare.CELL
            )
        }
    }

    @Test
    fun twoBeadsTradingPlacesIsNoticed() {
        val a = beads.nearest(20.0, 30.0)
        val b = (0 until beads.colour.size).first { it != a && beads.colour[it] != beads.colour[a] && hypot(beads.x[it] - beads.x[a], beads.y[it] - beads.y[a]) < 12 }
        val colour = beads.colour.copyOf()
        colour[a] = beads.colour[b]
        colour[b] = beads.colour[a]
        val r = compare("swap", SyntheticSeal(beads.copy(colour = colour)))
        assertTrue("verdict ${r.verdict}", r.verdict == Verdict.SUSPECT || r.verdict == Verdict.CHANGED)
        assertTrue(r.changedCells >= 2)
    }

    @Test
    fun aReshuffledPatternIsChanged() {
        // Same beads, new arrangement - what opening the case does.
        val rnd = Random(99)
        val colour = beads.colour.copyOf()
        for (i in colour.indices.reversed()) {
            val j = rnd.nextInt(i + 1)
            val t = colour[i]; colour[i] = colour[j]; colour[j] = t
        }
        val r = compare("shuffled", SyntheticSeal(beads.copy(colour = colour)))
        assertEquals(Verdict.CHANGED, r.verdict)
        assertTrue("only ${r.changedCells} cells flagged", r.changedCells > 0.3 * r.grid * r.grid)
    }

    @Test
    fun aPatchOfBeadsThatSlidSidewaysIsChanged() {
        val x = beads.x.copyOf()
        val y = beads.y.copyOf()
        val colour = beads.colour.copyOf()
        // Shift one row segment along by one bead.
        val row = beads.rows / 2
        for (c in 4 until 12) colour[row * beads.cols + c] = beads.colour[row * beads.cols + c - 1]
        val r = compare("slid", SyntheticSeal(beads.copy(colour = colour, x = x, y = y)))
        assertEquals(Verdict.CHANGED, r.verdict)
    }

    @Test
    fun glareOverTheWindowAsksForAnotherPhoto() {
        val glare = Shot(tiltX = 3.0, glare = 0.11, glareAtX = 0.45, glareAtY = 0.5, seed = 8)
        val r = compare("glare", seal, glare)
        assertEquals(Verdict.RETAKE_GLARE, r.verdict)
    }

    @Test
    fun aBadlyBlurredPhotoIsNeverCalledChanged() {
        val r = compare("blur", seal, Shot(tiltY = 4.0, blur = 6, seed = 9))
        assertTrue("verdict ${r.verdict}", r.verdict == Verdict.INTACT || r.verdict == Verdict.RETAKE_BLUR)
    }

    @Test
    fun smallerBeadsStillWork() {
        val fine = BeadPattern.random(seed = 21, pitch = 2.2)
        val fineSeal = SyntheticSeal(fine)
        val reference = SealFrame.rectify(fineSeal.render(enrolShot), corners(fineSeal.render(enrolShot)))

        val same = SealCompare.compare(reference, canonical(fineSeal.render(laterShot)))
        assertEquals(Verdict.INTACT, same.verdict)

        val i = fine.nearest(30.0, 30.0)
        val colour = fine.colour.copyOf()
        colour[i] = BeadPattern.PALETTE.first { it != colour[i] && it != 0xECEFF1 }
        val one = SealCompare.compare(reference, canonical(SyntheticSeal(fine.copy(colour = colour)).render(laterShot)))
        assertTrue("verdict ${one.verdict}", one.verdict != Verdict.INTACT)
    }

    // ── Geometry helpers ──────────────────────────────────────────────────────

    @Test
    fun squareToQuadHitsItsCorners() {
        val q = listOf(Pt(10.0, 20.0), Pt(410.0, 35.0), Pt(380.0, 300.0), Pt(-5.0, 280.0))
        val m = SquareToQuad(q)
        val uv = listOf(0.0 to 0.0, 1.0 to 0.0, 1.0 to 1.0, 0.0 to 1.0)
        for (i in 0 until 4) {
            assertEquals(q[i].x, m.x(uv[i].first, uv[i].second), 1e-9)
            assertEquals(q[i].y, m.y(uv[i].first, uv[i].second), 1e-9)
        }
    }

    @Test
    fun fourQuarterTurnsBringAnImageBack() {
        val rnd = Random(1)
        val img = PixelImage(8, 8, IntArray(64) { rnd.nextInt() })
        var turned = img
        repeat(4) { turned = SealFrame.rotate(turned, 1) }
        assertTrue(turned.pixels.contentEquals(img.pixels))
        assertTrue(SealFrame.rotate(SealFrame.rotate(img, 1), 3).pixels.contentEquals(img.pixels))
        // One clockwise turn moves the top-left pixel to the top-right.
        assertEquals(img.pixels[0], SealFrame.rotate(img, 1).pixels[7])
    }
}
