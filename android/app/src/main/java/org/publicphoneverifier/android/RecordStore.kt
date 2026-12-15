package org.publicphoneverifier.android

import android.util.AtomicFile
import android.content.Context
import core.AttestationRecord
import core.ResultStatus
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Base64

/** One file per chain, atomic and monotonic; duplicate slot/hash pairs are rejected. */
internal class RecordStore(private val context: Context, chain: ChainChoice = ChainChoice.BITCOIN,
                           private val verifySignature: (ByteArray, ByteArray) -> Boolean = DeviceSigner(context)::verifyPersisted) {
    private val file = AtomicFile(File(context.filesDir, chain.recordFile))
    data class Saved(val slot: Long, val blockHash: String, val status: String, val checkedAt: Long,
                     val keyKind: String, val signature: String, val canonicalHash: String, val chainIdentifier: String,
                     val certificateChainHash: String, val canonical: String = "")

    fun read(): Saved? = synchronized(LOCK) {
        if (!file.baseFile.exists()) return@synchronized null
        val bytes = file.openRead().use { it.readBytes() }
        val j = JSONObject(bytes.toString(Charsets.UTF_8))
        val canonical = Base64.getDecoder().decode(j.getString("canonical"))
        require(sha256(canonical) == j.getString("canonicalHash")) { "STORE_CANONICAL_HASH_MISMATCH" }
        val signature = Base64.getDecoder().decode(j.getString("signature"))
        val chainHash = j.optString("certificateChainHash", "")
        if (chainHash.isNotBlank()) AttestationChainStore(context).read(chainHash)
        require(verifySignature(canonical, signature)) { "STORE_SIGNATURE_INVALID" }
        val canonicalLines = canonical.toString(Charsets.UTF_8).split('\n')
        require(canonicalLines.size >= 8 && canonicalLines[0] == j.getLong("slot").toString() &&
            canonicalLines[1] == j.getString("blockHash") && canonicalLines[5] == j.getString("status").lowercase()) {
            "STORE_METADATA_MISMATCH"
        }
        require(j.getLong("slot") >= 0 && j.getString("blockHash").isNotBlank()) { "STORE_RECORD_INVALID" }
        Saved(j.getLong("slot"), j.getString("blockHash"), j.getString("status"), j.getLong("checkedAt"),
            j.getString("keyKind"), j.getString("signature"), j.getString("canonicalHash"), canonicalLines[7], chainHash, j.getString("canonical"))
    }

    fun save(record: AttestationRecord, signature: ByteArray, keyKind: String, checkedAt: Long,
             certificateChainHash: String = "") = synchronized(LOCK) {
        require(record.status == ResultStatus.VERIFIED) { "ONLY_VERIFIED_RECORDS_MAY_BE_STORED" }
        if (certificateChainHash.isNotBlank()) AttestationChainStore(context).read(certificateChainHash)
        val prior = read()
        SlotGuard.requireAdvance(prior?.slot, record.slot)
        val bytes = record.canonicalBytes()
        val j = JSONObject().put("slot", record.slot).put("blockHash", record.blockHash)
            .put("status", record.status.name).put("checkedAt", checkedAt).put("keyKind", keyKind)
            .put("signature", Base64.getEncoder().encodeToString(signature))
            .put("canonical", Base64.getEncoder().encodeToString(bytes)).put("canonicalHash", sha256(bytes))
            .put("certificateChainHash", certificateChainHash)
        val out = file.startWrite()
        try { out.write(j.toString().toByteArray(Charsets.UTF_8)); out.fd.sync(); file.finishWrite(out) }
        catch (t: Throwable) { file.failWrite(out); throw t }
    }
    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    companion object { private val LOCK = Any() }
}

internal object SlotGuard {
    fun requireAdvance(previous: Long?, next: Long) {
        require(next >= 0) { "INVALID_RECORD_SLOT" }
        require(previous == null || next > previous) { if (previous == next) "DUPLICATE_SLOT" else "SLOT_ROLLBACK" }
    }
}
