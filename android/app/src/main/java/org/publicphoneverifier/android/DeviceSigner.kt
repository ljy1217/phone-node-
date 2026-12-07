package org.publicphoneverifier.android

import android.os.Build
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

/** The only signing entry point accepts the core's read-only attestation interface. */
internal class DeviceSigner {
    data class KeyInfo(val alias: String, val hardware: String)
    private val alias = "n2.device-attestation.ecdsa-p256.v1"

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
        return KeyInfo(alias, hardwareKind())
    }

    private fun hardwareKind(): String {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val privateKey = ks.getKey(alias, null) as java.security.PrivateKey
        val info = KeyFactory.getInstance(privateKey.algorithm, "AndroidKeyStore")
            .getKeySpec(privateKey, AndroidKeyInfo::class.java)
        val hardware = if (Build.VERSION.SDK_INT >= 31) when (info.securityLevel) {
            KeyProperties.SECURITY_LEVEL_STRONGBOX -> "StrongBox"
            KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "TEE"
            else -> error("HARDWARE_KEYSTORE_REQUIRED")
        } else if (info.isInsideSecureHardware) "TEE/StrongBox (세부 구분 API 없음)" else error("HARDWARE_KEYSTORE_REQUIRED")
        return hardware
    }

    @Synchronized private fun ensureKey() {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (ks.containsAlias(alias)) return
        try { generate(true) } catch (_: Exception) { generate(false) }
        hardwareKind() // refuse software-only keys
    }

    private fun generate(strongBox: Boolean) {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .apply { if (strongBox && Build.VERSION.SDK_INT >= 28) setIsStrongBoxBacked(true) }
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply { initialize(spec); generateKeyPair() }
    }

    fun verifyPersisted(canonical: ByteArray, signature: ByteArray): Boolean = runCatching {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val cert = ks.getCertificate(alias) ?: return false
        Signature.getInstance("SHA256withECDSA").run { initVerify(cert); update(canonical); verify(signature) }
    }.getOrDefault(false)
}
