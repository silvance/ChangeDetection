package com.tscm.changedetection.seal

import android.graphics.Bitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Seal mode end to end the way the app drives it: JPEG bytes in, a stored seal
 * and a verdict out. Runs Android's real image codecs (Robolectric native
 * graphics), so the JPEG compression and the PNG round trip are the real thing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SealEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** Stands in for the Keystore: signs by reversing the payload. */
    private class FakeSigner(private val key: Byte = 1) : SealSigner {
        override fun sign(payload: ByteArray) = payload.reversedArray() + key
        override fun verify(payload: ByteArray, signature: ByteArray) = sign(payload).contentEquals(signature)
        override fun fingerprint() = "fake-$key"
    }

    private val beads = BeadPattern.random(seed = 7)
    private val seal = SyntheticSeal(beads)
    private val enrolShot = Shot(tiltX = 4.0, tiltY = -3.0, roll = 2.0, seed = 11, chromaSubsample = false)
    private val laterShot = Shot(
        tiltX = -8.0, tiltY = 10.0, roll = -5.0, distance = 280.0, exposure = 0.85,
        whiteBalance = doubleArrayOf(1.05, 1.0, 0.92), gradient = 0.3, lightX = 0.05, seed = 23,
        chromaSubsample = false,
    )

    private lateinit var root: File
    private lateinit var store: SealStore

    @Before
    fun setUp() {
        root = tmp.newFolder("seals")
        store = SealStore(root, FakeSigner())
    }

    private fun jpeg(image: PixelImage, quality: Int = 88): ByteArray {
        val bitmap = SealPhoto.toBitmap(image)
        val out = ByteArrayOutputStream()
        assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out))
        return out.toByteArray()
    }

    private fun enrol(): Seal {
        val result = SealEngine.enrol(store, "Laptop case", jpeg(seal.render(enrolShot)))
        assertTrue("enrolment gave $result", result is SealEngine.Enrolment.Saved)
        return (result as SealEngine.Enrolment.Saved).seal
    }

    @Test
    fun enrolStoresASignedSealThatSurvivesAReload() {
        val made = enrol()
        assertEquals("Laptop case", made.name)
        assertNotNull(made.signature)
        assertEquals("fake-1", made.keyFingerprint)
        assertTrue("aspect ${made.aspect}", made.aspect > 1.2 && made.aspect < 1.7)

        val reloaded = SealStore(root, FakeSigner()).list()
        assertEquals(1, reloaded.size)
        assertEquals(made, reloaded[0])
        assertEquals(made, store.get(made.id))
        assertNull(store.get("../" + made.id))
        assertNull(store.get("not-a-seal"))
    }

    @Test
    fun sameSealPhotographedAgainIsIntactAndLogged() {
        val made = enrol()
        val result = SealEngine.check(store, made, jpeg(seal.render(laterShot), quality = 82), now = 5000)
        assertTrue("check gave $result", result is SealEngine.Check.Done)
        result as SealEngine.Check.Done
        assertEquals(Verdict.INTACT, result.result.verdict)

        val log = store.get(made.id)!!.checks
        assertEquals(1, log.size)
        assertEquals(Verdict.INTACT, log[0].verdict)
        assertEquals(5000L, log[0].at)
        // Nothing differed, so no evidence photo is kept.
        assertFalse(log[0].hasEvidence)
        assertFalse(File(root, "${made.id}/checks").exists())
    }

    @Test
    fun aReshuffledSealIsChangedAndTheEvidenceIsKept() {
        val made = enrol()
        val colour = beads.colour.copyOf()
        val rnd = java.util.Random(4)
        for (i in colour.indices.reversed()) {
            val j = rnd.nextInt(i + 1)
            val t = colour[i]; colour[i] = colour[j]; colour[j] = t
        }
        val photo = jpeg(SyntheticSeal(beads.copy(colour = colour)).render(laterShot))
        val result = SealEngine.check(store, made, photo, now = 7000) as SealEngine.Check.Done
        assertEquals(Verdict.CHANGED, result.result.verdict)

        val logged = store.get(made.id)!!.lastCheck!!
        assertEquals(Verdict.CHANGED, logged.verdict)
        assertTrue(logged.hasEvidence)
        assertTrue(File(root, "${made.id}/checks/7000.jpg").readBytes().contentEquals(photo))
        assertNotNull(SealPhoto.fromPng(File(root, "${made.id}/checks/7000.png").readBytes()))
    }

    @Test
    fun aSingleMovedBeadIsNotCalledIntact() {
        val made = enrol()
        val i = beads.nearest(40.0, 25.0)
        val colour = beads.colour.copyOf()
        colour[i] = BeadPattern.PALETTE.first { it != colour[i] && it != 0xECEFF1 }
        val photo = jpeg(SyntheticSeal(beads.copy(colour = colour)).render(laterShot))
        val result = SealEngine.check(store, made, photo) as SealEngine.Check.Done
        assertTrue("verdict ${result.result.verdict}", result.result.verdict != Verdict.INTACT)
        assertTrue(result.result.changedCells in 1..8)
    }

    @Test
    fun aPhotoWithoutTheMarksIsNotLogged() {
        val made = enrol()
        val covered = SyntheticSeal(beads, hiddenMarks = setOf(1)).render(laterShot)
        val result = SealEngine.check(store, made, jpeg(covered))
        assertTrue("check gave $result", result is SealEngine.Check.NoMarks)
        assertEquals(3, (result as SealEngine.Check.NoMarks).marksSeen)
        assertTrue(store.get(made.id)!!.checks.isEmpty())

        assertTrue(SealEngine.check(store, made, "not a photo".toByteArray()) is SealEngine.Check.Unreadable)
        assertTrue(SealEngine.enrol(store, "x", ByteArray(0)) is SealEngine.Enrolment.Unreadable)
        assertTrue(SealEngine.enrol(store, "x", jpeg(covered)) is SealEngine.Enrolment.NoMarks)
        assertEquals("a failed enrolment must not leave a seal behind", 1, store.list().size)
    }

    @Test
    fun aSwappedReferenceIsRefused() {
        val made = enrol()
        val later = jpeg(seal.render(laterShot))

        // Someone replaces the stored reference with a picture of the new pattern.
        val canonical = File(root, "${made.id}/reference.png")
        val original = canonical.readBytes()
        val other = SyntheticSeal(BeadPattern.random(seed = 99)).render(enrolShot)
        val forged = when (val f = MarkerFinder.find(other)) {
            is MarkerFinder.Result.Found -> SealPhoto.toPng(SealFrame.rectify(other, f.corners))
            else -> throw AssertionError("no marks in the forged photo")
        }
        canonical.writeBytes(forged)
        assertTrue(SealEngine.check(store, made, later) is SealEngine.Check.ReferenceDamaged)

        // ...and also rewrites the recorded hash to match: the signature catches it.
        val record = File(root, "${made.id}/seal.json")
        record.writeText(record.readText().replace(made.canonicalSha256, SealStore.sha256(forged)))
        val doctored = store.get(made.id)!!
        assertEquals(SealStore.sha256(forged), doctored.canonicalSha256)
        assertTrue(SealEngine.check(store, doctored, later) is SealEngine.Check.ReferenceDamaged)

        // A different phone's key does not verify it either.
        canonical.writeBytes(original)
        val elsewhere = SealStore(root, FakeSigner(key = 2))
        assertTrue(SealEngine.check(elsewhere, made, later) is SealEngine.Check.ReferenceDamaged)

        // Put back as it was, it checks out again.
        record.writeText(record.readText().replace(SealStore.sha256(forged), made.canonicalSha256))
        assertTrue(SealEngine.check(store, store.get(made.id)!!, later) is SealEngine.Check.Done)
        assertTrue(store.get(made.id)!!.checks.size == 1)
    }

    @Test
    fun deletingASealRemovesItsFiles() {
        val made = enrol()
        store.delete("../${made.id}")
        assertEquals(1, store.list().size)
        store.delete(made.id)
        assertTrue(store.list().isEmpty())
        assertFalse(File(root, made.id).exists())
    }

    @Test
    fun displayImageTakesTheShapeOfTheWindow() {
        val square = PixelImage(SealFrame.CANON, SealFrame.CANON, IntArray(SealFrame.CANON * SealFrame.CANON) { 0xFF336699.toInt() })
        val wide = SealPhoto.forDisplay(square, 1.5)
        assertEquals(960, wide.width)
        assertEquals(640, wide.height)
        val tall = SealPhoto.forDisplay(square, 0.5)
        assertEquals(480, tall.width)
        assertEquals(960, tall.height)
    }
}
