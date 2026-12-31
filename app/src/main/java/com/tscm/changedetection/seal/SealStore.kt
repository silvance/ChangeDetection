package com.tscm.changedetection.seal

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/** One comparison of a seal against its reference. */
data class SealCheck(
    val at: Long,
    val verdict: Verdict,
    val changedCells: Int,
    val comparedCells: Int,
    val unreadableCells: Int,
    /** True when the check photo and the marked-up result were kept on disk. */
    val hasEvidence: Boolean,
)

data class Seal(
    val id: String,
    val name: String,
    val createdAt: Long,
    /** Width : height of the sealed window as first photographed, for display. */
    val aspect: Double,
    val photoSha256: String,
    val canonicalSha256: String,
    /** Base64 signature over [SealStore.signingPayload], or null if the phone could not sign. */
    val signature: String?,
    val keyFingerprint: String?,
    val checks: List<SealCheck>,
) {
    val lastCheck: SealCheck? get() = checks.lastOrNull()
}

/** Signs seal records. An interface so tests can run without the Android Keystore. */
interface SealSigner {
    fun sign(payload: ByteArray): ByteArray
    fun verify(payload: ByteArray, signature: ByteArray): Boolean
    fun fingerprint(): String
}

/** The stored reference no longer matches what was recorded when the seal was made. */
class SealIntegrityException(message: String) : Exception(message)

/**
 * Seals on disk, one folder each under [root]:
 *
 *     <id>/seal.json        name, hashes, signature, check log
 *     <id>/reference.jpg    the photo taken when the seal was made
 *     <id>/reference.png    that photo straightened to the canonical frame
 *     <id>/checks/<at>.jpg  check photo, kept when the check was not INTACT
 *     <id>/checks/<at>.png  the same check with differing cells outlined
 *
 * The comparison only means something if the reference is the one that was
 * enrolled, so both reference files are hashed, the hashes are signed with the
 * phone's key, and every read re-checks them.
 */
class SealStore(private val root: File, private val signer: SealSigner?) {

    fun list(): List<Seal> {
        val dirs = root.listFiles { f -> f.isDirectory && ID.matches(f.name) } ?: return emptyList()
        return dirs.mapNotNull { read(it) }.sortedByDescending { it.createdAt }
    }

    fun get(id: String): Seal? {
        if (!ID.matches(id)) return null
        val dir = File(root, id)
        return if (dir.isDirectory) read(dir) else null
    }

    fun create(
        name: String,
        photo: ByteArray,
        canonicalPng: ByteArray,
        aspect: Double,
        now: Long = System.currentTimeMillis(),
    ): Seal {
        val id = UUID.randomUUID().toString()
        val dir = File(root, id)
        if (!dir.mkdirs()) throw java.io.IOException("could not create ${dir.name}")
        try {
            File(dir, PHOTO).writeBytes(photo)
            File(dir, CANONICAL).writeBytes(canonicalPng)
            val photoHash = sha256(photo)
            val canonicalHash = sha256(canonicalPng)
            // A phone whose keystore misbehaves still gets a usable seal; it is
            // just recorded as unsigned.
            val signature = signer?.let { s ->
                runCatching { s.sign(signingPayload(id, now, photoHash, canonicalHash)) }.getOrNull()
            }
            val seal = Seal(
                id = id,
                name = name,
                createdAt = now,
                aspect = aspect,
                photoSha256 = photoHash,
                canonicalSha256 = canonicalHash,
                signature = signature?.let { Base64.getEncoder().encodeToString(it) },
                keyFingerprint = if (signature != null) runCatching { signer?.fingerprint() }.getOrNull() else null,
                checks = emptyList(),
            )
            write(dir, seal)
            return seal
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw e
        }
    }

    /** The canonical reference image (PNG bytes), after confirming nothing has been altered. */
    fun readReference(seal: Seal): ByteArray {
        val dir = File(root, seal.id)
        val photo = File(dir, PHOTO)
        val canonical = File(dir, CANONICAL)
        if (!photo.isFile || !canonical.isFile) throw SealIntegrityException("reference files are missing")
        val canonicalBytes = canonical.readBytes()
        if (sha256(canonicalBytes) != seal.canonicalSha256 || sha256(photo.readBytes()) != seal.photoSha256) {
            throw SealIntegrityException("reference does not match its recorded hash")
        }
        if (seal.signature != null && signer != null) {
            val payload = signingPayload(seal.id, seal.createdAt, seal.photoSha256, seal.canonicalSha256)
            val signature = runCatching { Base64.getDecoder().decode(seal.signature) }.getOrNull()
            if (signature == null || !signer.verify(payload, signature)) {
                throw SealIntegrityException("reference signature does not verify with this phone's key")
            }
        }
        return canonicalBytes
    }

    fun canonicalFile(seal: Seal): File = File(File(root, seal.id), CANONICAL)

    fun recordCheck(seal: Seal, check: SealCheck, photo: ByteArray?, overlayPng: ByteArray?): Seal {
        val dir = File(root, seal.id)
        var saved = check.copy(hasEvidence = false)
        if (photo != null && overlayPng != null) {
            val checks = File(dir, CHECKS)
            checks.mkdirs()
            File(checks, "${check.at}.jpg").writeBytes(photo)
            File(checks, "${check.at}.png").writeBytes(overlayPng)
            saved = check.copy(hasEvidence = true)
        }
        val updated = seal.copy(checks = seal.checks + saved)
        write(dir, updated)
        return updated
    }

    fun delete(id: String) {
        if (!ID.matches(id)) return
        File(root, id).deleteRecursively()
    }

    private fun read(dir: File): Seal? = runCatching {
        val o = JSONObject(File(dir, RECORD).readText())
        val checks = o.optJSONArray("checks") ?: JSONArray()
        Seal(
            id = dir.name,
            name = o.getString("name"),
            createdAt = o.getLong("createdAt"),
            aspect = o.optDouble("aspect", 1.0),
            photoSha256 = o.getString("photoSha256"),
            canonicalSha256 = o.getString("canonicalSha256"),
            signature = if (o.isNull("signature")) null else o.getString("signature"),
            keyFingerprint = if (o.isNull("keyFingerprint")) null else o.getString("keyFingerprint"),
            checks = List(checks.length()) { i ->
                val c = checks.getJSONObject(i)
                SealCheck(
                    at = c.getLong("at"),
                    verdict = Verdict.valueOf(c.getString("verdict")),
                    changedCells = c.getInt("changedCells"),
                    comparedCells = c.getInt("comparedCells"),
                    unreadableCells = c.optInt("unreadableCells", 0),
                    hasEvidence = c.optBoolean("hasEvidence", false),
                )
            },
        )
    }.getOrNull()

    private fun write(dir: File, seal: Seal) {
        val o = JSONObject()
        o.put("format", FORMAT)
        o.put("name", seal.name)
        o.put("createdAt", seal.createdAt)
        o.put("aspect", seal.aspect)
        o.put("photoSha256", seal.photoSha256)
        o.put("canonicalSha256", seal.canonicalSha256)
        o.put("signature", seal.signature ?: JSONObject.NULL)
        o.put("keyFingerprint", seal.keyFingerprint ?: JSONObject.NULL)
        val checks = JSONArray()
        for (c in seal.checks) {
            checks.put(
                JSONObject()
                    .put("at", c.at)
                    .put("verdict", c.verdict.name)
                    .put("changedCells", c.changedCells)
                    .put("comparedCells", c.comparedCells)
                    .put("unreadableCells", c.unreadableCells)
                    .put("hasEvidence", c.hasEvidence)
            )
        }
        o.put("checks", checks)
        // Write beside the record and rename over it, so a crash mid-write
        // cannot leave a half-written seal.json behind.
        val tmp = File(dir, "$RECORD.tmp")
        tmp.writeText(o.toString(2))
        val target = File(dir, RECORD)
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) throw java.io.IOException("could not save ${target.name}")
        }
    }

    companion object {
        private const val FORMAT = "pixelsentinel-seal-v1"
        private const val RECORD = "seal.json"
        private const val PHOTO = "reference.jpg"
        private const val CANONICAL = "reference.png"
        private const val CHECKS = "checks"
        private val ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

        /** Exactly what the phone's key signs for a seal. */
        fun signingPayload(id: String, createdAt: Long, photoSha256: String, canonicalSha256: String): ByteArray =
            "$FORMAT\n$id\n$createdAt\n$photoSha256\n$canonicalSha256\n".toByteArray(Charsets.UTF_8)

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
