package org.publicphoneverifier.android

import android.content.Context
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64

internal data class SavedCertificateChain(val certificatesDer: List<ByteArray>, val sha256: String)

internal class AttestationChainStore(context: Context) {
    private val file = AtomicFile(File(context.filesDir, "key-attestation-chain-v1.json"))

    @Synchronized fun save(chain: List<ByteArray>): String {
        require(chain.isNotEmpty() && chain.size <= MAX_CHAIN_CERTIFICATES) { "CERT_CHAIN_SIZE_INVALID" }
        require(chain.sumOf { it.size.toLong() } <= MAX_CHAIN_BYTES) { "CERT_CHAIN_BYTE_LIMIT" }
        val hash = chainHash(chain)
        val json = JSONObject().put("version", 1).put("sha256", hash)
            .put("certificates", org.json.JSONArray(chain.map { Base64.getEncoder().encodeToString(it) }))
        val output = file.startWrite()
        try {
            output.write(json.toString().toByteArray(Charsets.UTF_8))
            output.fd.sync()
            file.finishWrite(output)
        } catch (t: Throwable) {
            file.failWrite(output)
            throw t
        }
        return hash
    }

    @Synchronized fun read(expectedSha256: String? = null): SavedCertificateChain {
        val json = JSONObject(file.openRead().use { it.readBytes().toString(Charsets.UTF_8) })
        require(json.getInt("version") == 1) { "CERT_CHAIN_VERSION_INVALID" }
        val array = json.getJSONArray("certificates")
        require(array.length() in 1..MAX_CHAIN_CERTIFICATES) { "CERT_CHAIN_SIZE_INVALID" }
        val chain = (0 until array.length()).map { Base64.getDecoder().decode(array.getString(it)) }
        require(chain.sumOf { it.size.toLong() } <= MAX_CHAIN_BYTES) { "CERT_CHAIN_BYTE_LIMIT" }
        val actual = chainHash(chain)
        require(actual == json.getString("sha256")) { "CERT_CHAIN_HASH_MISMATCH" }
        if (expectedSha256 != null) require(actual == expectedSha256) { "RECORD_CERT_CHAIN_HASH_MISMATCH" }
        return SavedCertificateChain(chain, actual)
    }

    fun exists(): Boolean = file.baseFile.exists()

    private fun chainHash(chain: List<ByteArray>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        chain.forEach { cert -> digest.update(ByteBuffer.allocate(4).putInt(cert.size).array()); digest.update(cert) }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    companion object {
        private const val MAX_CHAIN_CERTIFICATES = 8
        private const val MAX_CHAIN_BYTES = 512 * 1024L
    }
}
