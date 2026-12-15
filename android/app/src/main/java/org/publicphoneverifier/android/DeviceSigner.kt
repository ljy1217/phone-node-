package org.publicphoneverifier.android

import android.os.Build
import android.content.Context
import core.AttestationRecord
import core.ResultStatus
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.KeyInfo as AndroidKeyInfo
import java.security.KeyFactory
import org.publicphoneverifier.attestation.KeyAttestationVerifier

/** The only signing entry point accepts the core's read-only attestation interface. */
internal class DeviceSigner(private val context: Context) {
    data class KeyInfo(
        val alias: String,
        val hardware: String,
        val challenge: ByteArray,
        val certificateChain: List<ByteArray>,
        val nodePublicKeySha256: String,
        val appIdentity: AppSigningIdentity
    )
    private val alias = "n2.device-attestation.ecdsa-p256.v2"
    private val legacyAlias = "n2.device-attestation.ecdsa-p256.v1"

    @Synchronized fun signRecord(record: AttestationRecord): ByteArray {
        require(record.status == ResultStatus.VERIFIED) { "ONLY_VERIFIED_RECORDS_MAY_BE_SIGNED" }
        require(record.slot >= 0) { "INVALID_RECORD_SLOT" }
        ensureKey()
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val privateKey = (ks.getKey(alias, null) as? java.security.PrivateKey)
            ?: error("KEYSTORE_PRIVATE_KEY_MISSING")
        return Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(record.canonicalBytes())
            sign()
        }
    }

    fun keyInfo(): KeyInfo {
        ensureKey()
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val chain = ks.getCertificateChain(alias)?.map { it.encoded.copyOf() } ?: error("ATTESTATION_CERTIFICATE_CHAIN_MISSING")
        require(chain.isNotEmpty()) { "ATTESTATION_CERTIFICATE_CHAIN_EMPTY" }
        val leaf = ks.getCertificate(alias) ?: error("KEYSTORE_CERTIFICATE_MISSING")
        val identity = AppSigningIdentityProvider.current(context)
        return KeyInfo(alias, hardwareKind(), identity.challenge, chain,
            KeyAttestationVerifier.sha256Hex(leaf.publicKey.encoded), identity)
    }

    private fun hardwareKind(): String {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val privateKey = ks.getKey(alias, null) as java.security.PrivateKey
        val info = KeyFactory.getInstance(privateKey.algorithm, "AndroidKeyStore")
            .getKeySpec(privateKey, AndroidKeyInfo::class.java)
        val hardware = if (Build.VERSION.SDK_INT >= 31) when (info.securityLevel) {
            KeyProperties.SECURITY_LEVEL_STRONGBOX -> "StrongBox"
            KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "TEE"
            else -> softwareOnly()
        } else if (info.isInsideSecureHardware) "보안 칩 (TEE/StrongBox)" else softwareOnly()
        return hardware
    }

    private fun softwareOnly(): String =
        if (context.resources.getBoolean(R.bool.allow_software_key)) "소프트웨어 (시험용)" else error("HARDWARE_KEYSTORE_REQUIRED")

    @Synchronized private fun ensureKey() {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (ks.containsAlias(alias)) return
        val challenge = AppSigningIdentityProvider.current(context).challenge
        // Best protection first. Some phones refuse key certificates; they still get a hardware key.
        val choices = listOfNotNull(if (Build.VERSION.SDK_INT >= 28) true to challenge else null, false to challenge, false to null)
        var failure: Exception? = null
        for ((strongBox, proof) in choices) {
            try { generate(strongBox, proof); failure = null; break } catch (e: Exception) {
                failure = e
                KeyStore.getInstance("AndroidKeyStore").apply { load(null); if (containsAlias(alias)) deleteEntry(alias) }
            }
        }
        failure?.let { throw IllegalStateException("KEYSTORE_KEY_CREATION_FAILED", it) }
        hardwareKind() // refuse software-only keys
    }

    private fun generate(strongBox: Boolean, challenge: ByteArray?) {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .apply { if (challenge != null) setAttestationChallenge(challenge) }
            .apply { if (strongBox && Build.VERSION.SDK_INT >= 28) setIsStrongBoxBacked(true) }
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply { initialize(spec); generateKeyPair() }
    }

    /** Short public node number shown on screen: the first six hex digits of the public key hash. */
    fun nodeNumber(): String? = runCatching {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        ks.getCertificate(alias)?.let { "#" + KeyAttestationVerifier.sha256Hex(it.publicKey.encoded).take(6).uppercase() }
    }.getOrNull()

    fun verifyPersisted(canonical: ByteArray, signature: ByteArray): Boolean = runCatching {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        listOf(alias, legacyAlias).mapNotNull { ks.getCertificate(it) }.any { cert ->
            Signature.getInstance("SHA256withECDSA").run { initVerify(cert); update(canonical); verify(signature) }
        }
    }.getOrDefault(false)
}
