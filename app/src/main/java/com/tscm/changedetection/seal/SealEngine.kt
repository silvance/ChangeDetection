package com.tscm.changedetection.seal

/**
 * The two things a user does with a seal: make one from a photo, and check a
 * later photo against it. Ties the vision code to the store.
 */
object SealEngine {

    sealed class Enrolment {
        class Saved(val seal: Seal, val canonical: PixelImage) : Enrolment()
        class NoMarks(val problem: MarkerFinder.Problem, val marksSeen: Int) : Enrolment()
        /** The bytes were not a readable image. */
        object Unreadable : Enrolment()
    }

    sealed class Check {
        class Done(
            val seal: Seal,
            val reference: PixelImage,
            val result: Comparison,
        ) : Check()
        class NoMarks(val problem: MarkerFinder.Problem, val marksSeen: Int) : Check()
        object Unreadable : Check()
        /** The stored reference failed its integrity check; the seal cannot vouch for anything. */
        class ReferenceDamaged(val reason: String) : Check()
    }

    fun enrol(store: SealStore, name: String, photo: ByteArray): Enrolment {
        val image = SealPhoto.decode(photo) ?: return Enrolment.Unreadable
        val corners = when (val found = MarkerFinder.find(image)) {
            is MarkerFinder.Result.Found -> found.corners
            is MarkerFinder.Result.NotFound -> return Enrolment.NoMarks(found.problem, found.marksSeen)
        }
        val canonical = SealFrame.rectify(image, corners)
        val seal = store.create(name, photo, SealPhoto.toPng(canonical), apparentAspect(corners))
        return Enrolment.Saved(seal, canonical)
    }

    fun check(store: SealStore, seal: Seal, photo: ByteArray, now: Long = System.currentTimeMillis()): Check {
        // Refuse to compare against a reference that is not the one enrolled,
        // before looking at the new photo at all.
        val reference = try {
            SealPhoto.fromPng(store.readReference(seal))
                ?: return Check.ReferenceDamaged("reference image cannot be read")
        } catch (e: SealIntegrityException) {
            return Check.ReferenceDamaged(e.message ?: "reference failed its integrity check")
        }
        if (reference.width != SealFrame.CANON || reference.height != SealFrame.CANON) {
            return Check.ReferenceDamaged("reference image has the wrong size")
        }

        val image = SealPhoto.decode(photo) ?: return Check.Unreadable
        val corners = when (val found = MarkerFinder.find(image)) {
            is MarkerFinder.Result.Found -> found.corners
            is MarkerFinder.Result.NotFound -> return Check.NoMarks(found.problem, found.marksSeen)
        }
        val result = SealCompare.compare(reference, SealFrame.rectify(image, corners))

        // A "retake" is not an answer about the seal, so it is not logged.
        val decisive = result.verdict == Verdict.INTACT ||
            result.verdict == Verdict.SUSPECT ||
            result.verdict == Verdict.CHANGED
        if (!decisive) return Check.Done(seal, reference, result)

        val record = SealCheck(
            at = now,
            verdict = result.verdict,
            changedCells = result.changedCells,
            comparedCells = result.comparedCells,
            unreadableCells = result.unreadableCells,
            hasEvidence = false,
        )
        // Keep the photo and the marked-up result whenever something differed.
        val keep = result.verdict != Verdict.INTACT
        val updated = store.recordCheck(
            seal,
            record,
            photo = if (keep) photo else null,
            overlayPng = if (keep) SealPhoto.toPng(SealCompare.overlay(result)) else null,
        )
        return Check.Done(updated, reference, result)
    }
}
