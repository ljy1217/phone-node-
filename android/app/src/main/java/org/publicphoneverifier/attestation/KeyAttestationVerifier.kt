package org.publicphoneverifier.attestation

import org.bouncycastle.asn1.ASN1Boolean
import org.bouncycastle.asn1.ASN1Enumerated
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1OctetString
import org.bouncycastle.asn1.ASN1Primitive
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.asn1.ASN1Set
import org.bouncycastle.asn1.ASN1TaggedObject
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64

enum class AttestationGrade { HARDWARE_ATTESTED, SOFTWARE_ONLY, FAILURE }

data class AttestationResult(
    val grade: AttestationGrade,
    val securityLevel: String,
    val deviceLocked: Boolean?,
    val verifiedBootState: String?,
    val reason: String
)

/** Android Keystore attestation parser and verifier. This class has no Android framework dependency. */
class KeyAttestationVerifier(
    private val trustedGoogleRoots: List<X509Certificate> = googleRoots()
) {
    fun verify(
        certificateChainDer: List<ByteArray>,
        expectedChallenge: ByteArray,
        expectedPackageName: String,
        expectedAppSigningCertificateSha256: Set<String>,
        expectedNodePublicKeySha256: String,
        revokedCertificateSerials: Set<String>,
        nowMillis: Long = System.currentTimeMillis()
    ): AttestationResult {
        return try {
            require(certificateChainDer.isNotEmpty() && certificateChainDer.size <= MAX_CHAIN_SIZE) { "CERT_CHAIN_SIZE_INVALID" }
            val chain = certificateChainDer.map(::parseCertificate)
            // Trust only the description closest to the root; the key check below ties it to this node's key.
            val descriptionCert = chain.lastOrNull { it.getExtensionValue(KEY_ATTESTATION_OID) != null }
                ?: error("KEY_ATTESTATION_EXTENSION_MISSING")
            val description = parseKeyDescription(descriptionCert.getExtensionValue(KEY_ATTESTATION_OID)!!)
            require(MessageDigest.isEqual(description.challenge, expectedChallenge)) { "ATTESTATION_CHALLENGE_MISMATCH" }
            require(description.applications.any { app ->
                app.packageName == expectedPackageName && app.signatureDigests.any { it in expectedAppSigningCertificateSha256 }
            }) { "ATTESTATION_APPLICATION_ID_MISMATCH" }
            require(sha256Hex(descriptionCert.publicKey.encoded) == expectedNodePublicKeySha256.lowercase()) {
                "ATTESTED_NODE_PUBLIC_KEY_MISMATCH"
            }

            if (description.attestationLevel == 0 || description.keyMintLevel == 0) {
                return AttestationResult(AttestationGrade.SOFTWARE_ONLY, "Software", null, null, "SOFTWARE_SECURITY_LEVEL")
            }

            val anchor = validateChain(chain, revokedCertificateSerials, nowMillis)
            require(anchor != null) { "GOOGLE_ATTESTATION_ROOT_NOT_FOUND" }
            val rootOfTrust = description.rootOfTrust ?: error("ROOT_OF_TRUST_MISSING")
            require(rootOfTrust.locked && rootOfTrust.bootState == 0) { "VERIFIED_BOOT_REQUIRED" }
            require(description.attestationLevel in 1..2 && description.keyMintLevel in 1..2) { "HARDWARE_SECURITY_LEVEL_REQUIRED" }
            val level = if (description.attestationLevel == 2 && description.keyMintLevel == 2) "StrongBox" else "TEE"
            AttestationResult(AttestationGrade.HARDWARE_ATTESTED, level, rootOfTrust.locked, "VERIFIED", "OK")
        } catch (e: Exception) {
            AttestationResult(AttestationGrade.FAILURE, "알 수 없음", null, null, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun validateChain(chain: List<X509Certificate>, revoked: Set<String>, nowMillis: Long): X509Certificate? {
        val roots = trustedGoogleRoots.associateBy(::certificateSha256)
        val last = chain.last()
        val includedRoot = roots[certificateSha256(last)]
        val path = if (includedRoot != null) chain.dropLast(1) else chain
        val anchor = includedRoot ?: trustedGoogleRoots.firstOrNull { root ->
            root.subjectX500Principal == last.issuerX500Principal && verifies(last, root)
        } ?: return null

        for (i in 0 until path.lastIndex) verifyIssuedBy(path[i], path[i + 1])
        if (path.isNotEmpty()) verifyIssuedBy(path.last(), anchor)
        path.forEach { cert ->
            val serial = cert.serialNumber.toString(16).lowercase().trimStart('0').ifEmpty { "0" }
            require(serial !in revoked) { "ATTESTATION_CERTIFICATE_REVOKED:$serial" }
            // Google documents that legacy factory-issued chains to f920... remain trusted after expiry.
            val factoryChain = anchor.subjectX500Principal.name.contains("f92009e853b6b045", ignoreCase = true)
            if (!factoryChain) cert.checkValidity(java.util.Date(nowMillis))
        }
        require(certificateSha256(anchor) in roots) { "GOOGLE_ROOT_PIN_MISMATCH" }
        return anchor
    }

    private fun verifyIssuedBy(child: X509Certificate, issuer: X509Certificate) {
        require(child.issuerX500Principal == issuer.subjectX500Principal) { "CERTIFICATE_ISSUER_MISMATCH" }
        require(issuer.basicConstraints >= 0) { "ISSUER_NOT_CA" }
        val keyUsage = issuer.keyUsage
        require(keyUsage == null || (keyUsage.size > 5 && keyUsage[5])) { "ISSUER_CANNOT_SIGN_CERTIFICATES" }
        child.verify(issuer.publicKey)
    }

    private fun verifies(child: X509Certificate, issuer: X509Certificate): Boolean = runCatching {
        if (child.issuerX500Principal != issuer.subjectX500Principal) false else {
            child.verify(issuer.publicKey)
            true
        }
    }.getOrDefault(false)

    private fun parseKeyDescription(extensionValue: ByteArray): ParsedDescription {
        val inner = ASN1OctetString.getInstance(ASN1Primitive.fromByteArray(extensionValue)).octets
        val seq = ASN1Sequence.getInstance(ASN1Primitive.fromByteArray(inner))
        require(seq.size() == 8) { "KEY_DESCRIPTION_FIELD_COUNT_INVALID" }
        val attestationLevel = ASN1Enumerated.getInstance(seq.getObjectAt(1)).value.intValueExact()
        val keyMintLevel = ASN1Enumerated.getInstance(seq.getObjectAt(3)).value.intValueExact()
        val challenge = ASN1OctetString.getInstance(seq.getObjectAt(4)).octets
        val software = ASN1Sequence.getInstance(seq.getObjectAt(6))
        val hardware = ASN1Sequence.getInstance(seq.getObjectAt(7))
        val appIds = (listOf(software, hardware)).flatMap(::parseApplications)
        val root = parseRootOfTrust(hardware) ?: parseRootOfTrust(software)
        return ParsedDescription(attestationLevel, keyMintLevel, challenge, appIds, root)
    }

    private fun parseApplications(authorizations: ASN1Sequence): List<AppIdentity> {
        val tag = findTag(authorizations, TAG_ATTESTATION_APPLICATION_ID) ?: return emptyList()
        val encoded = ASN1OctetString.getInstance(tag.explicitBaseObject).octets
        val appId = ASN1Sequence.getInstance(ASN1Primitive.fromByteArray(encoded))
        require(appId.size() == 2) { "ATTESTATION_APP_ID_INVALID" }
        val packages = ASN1Set.getInstance(appId.getObjectAt(0))
        val signatures = ASN1Set.getInstance(appId.getObjectAt(1)).map {
            // Android already stores the SHA-256 digest of each signing certificate here.
            ASN1OctetString.getInstance(it).octets.joinToString("") { b -> "%02x".format(b.toInt() and 0xff) }
        }.toSet()
        return packages.map { packageInfo ->
            val fields = ASN1Sequence.getInstance(packageInfo)
            require(fields.size() == 2) { "ATTESTATION_PACKAGE_INFO_INVALID" }
            AppIdentity(ASN1OctetString.getInstance(fields.getObjectAt(0)).octets.toString(Charsets.UTF_8), signatures)
        }
    }

    private fun parseRootOfTrust(authorizations: ASN1Sequence): RootOfTrust? {
        val tag = findTag(authorizations, TAG_ROOT_OF_TRUST) ?: return null
        val root = ASN1Sequence.getInstance(tag.explicitBaseObject)
        require(root.size() >= 3) { "ROOT_OF_TRUST_INVALID" }
        return RootOfTrust(
            ASN1Boolean.getInstance(root.getObjectAt(1)).isTrue,
            ASN1Enumerated.getInstance(root.getObjectAt(2)).value.intValueExact()
        )
    }

    private fun findTag(sequence: ASN1Sequence, number: Int): ASN1TaggedObject? = sequence.mapNotNull { element ->
        runCatching { ASN1TaggedObject.getInstance(element) }.getOrNull()?.takeIf { it.tagNo == number }
    }.firstOrNull()

    private fun parseCertificate(encoded: ByteArray): X509Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(encoded)) as X509Certificate

    private fun certificateSha256(cert: X509Certificate) = sha256Hex(cert.encoded)

    private data class AppIdentity(val packageName: String, val signatureDigests: Set<String>)
    private data class RootOfTrust(val locked: Boolean, val bootState: Int)
    private data class ParsedDescription(
        val attestationLevel: Int,
        val keyMintLevel: Int,
        val challenge: ByteArray,
        val applications: List<AppIdentity>,
        val rootOfTrust: RootOfTrust?
    )

    companion object {
        const val KEY_ATTESTATION_OID = "1.3.6.1.4.1.11129.2.1.17"
        private const val TAG_ROOT_OF_TRUST = 704
        private const val TAG_ATTESTATION_APPLICATION_ID = 709
        private const val MAX_CHAIN_SIZE = 8

        fun sha256Hex(value: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(value)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

        private fun googleRoots(): List<X509Certificate> = listOf(GOOGLE_ROOT_2022, GOOGLE_ROOT_2025).map { pem ->
            val der = Base64.getMimeDecoder().decode(pem.substringAfter("-----BEGIN CERTIFICATE-----").substringBefore("-----END CERTIFICATE-----"))
            CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        }

        // Pinned from Google's Android Key Attestation root endpoint, checked 2026-12-08.
        private const val GOOGLE_ROOT_2022 = """
-----BEGIN CERTIFICATE-----
MIIFHDCCAwSgAwIBAgIJAPHBcqaZ6vUdMA0GCSqGSIb3DQEBCwUAMBsxGTAXBgNV
BAUTEGY5MjAwOWU4NTNiNmIwNDUwHhcNMjIwMzIwMTgwNzQ4WhcNNDIwMzE1MTgw
NzQ4WjAbMRkwFwYDVQQFExBmOTIwMDllODUzYjZiMDQ1MIICIjANBgkqhkiG9w0B
AQEFAAOCAg8AMIICCgKCAgEAr7bHgiuxpwHsK7Qui8xUFmOr75gvMsd/dTEDDJdS
Sxtf6An7xyqpRR90PL2abxM1dEqlXnf2tqw1Ne4Xwl5jlRfdnJLmN0pTy/4lj4/7
tv0Sk3iiKkypnEUtR6WfMgH0QZfKHM1+di+y9TFRtv6y//0rb+T+W8a9nsNL/ggj
nar86461qO0rOs2cXjp3kOG1FEJ5MVmFmBGtnrKpa73XpXyTqRxB/M0n1n/W9nGq
C4FSYa04T6N5RIZGBN2z2MT5IKGbFlbC8UrW0DxW7AYImQQcHtGl/m00QLVWutHQ
oVJYnFPlXTcHYvASLu+RhhsbDmxMgJJ0mcDpvsC4PjvB+TxywElgS70vE0XmLD+O
JtvsBslHZvPBKCOdT0MS+tgSOIfga+z1Z1g7+DVagf7quvmag8jfPioyKvxnK/Eg
sTUVi2ghzq8wm27ud/mIM7AY2qEORR8Go3TVB4HzWQgpZrt3i5MIlCaY504LzSRi
igHCzAPlHws+W0rB5N+er5/2pJKnfBSDiCiFAVtCLOZ7gLiMm0jhO2B6tUXHI/+M
RPjy02i59lINMRRev56GKtcd9qO/0kUJWdZTdA2XoS82ixPvZtXQpUpuL12ab+9E
aDK8Z4RHJYYfCT3Q5vNAXaiWQ+8PTWm2QgBR/bkwSWc+NpUFgNPN9PvQi8WEg5Um
AGMCAwEAAaNjMGEwHQYDVR0OBBYEFDZh4QB8iAUJUYtEbEf/GkzJ6k8SMB8GA1Ud
IwQYMBaAFDZh4QB8iAUJUYtEbEf/GkzJ6k8SMA8GA1UdEwEB/wQFMAMBAf8wDgYD
VR0PAQH/BAQDAgIEMA0GCSqGSIb3DQEBCwUAA4ICAQB8cMqTllHc8U+qCrOlg3H7
174lmaCsbo/bJ0C17JEgMLb4kvrqsXZs01U3mB/qABg/1t5Pd5AORHARs1hhqGIC
W/nKMav574f9rZN4PC2ZlufGXb7sIdJpGiO9ctRhiLuYuly10JccUZGEHpHSYM2G
tkgYbZba6lsCPYAAP83cyDV+1aOkTf1RCp/lM0PKvmxYN10RYsK631jrleGdcdkx
oSK//mSQbgcWnmAEZrzHoF1/0gso1HZgIn0YLzVhLSA/iXCX4QT2h3J5z3znluKG
1nv8NQdxei2DIIhASWfu804CA96cQKTTlaae2fweqXjdN1/v2nqOhngNyz1361mF
mr4XmaKH/ItTwOe72NI9ZcwS1lVaCvsIkTDCEXdm9rCNPAY10iTunIHFXRh+7KPz
lHGewCq/8TOohBRn0/NNfh7uRslOSZ/xKbN9tMBtw37Z8d2vvnXq/YWdsm1+JLVw
n6yYD/yacNJBlwpddla8eaVMjsF6nBnIgQOf9zKSe06nSTqvgwUHosgOECZJZ1Eu
zbH4yswbt02tKtKEFhx+v+OTge/06V+jGsqTWLsfrOCNLuA8H++z+pUENmpqnnHo
vaI47gC+TNpkgYGkkBT6B/m/U01BuOBBTzhIlMEZq9qkDWuM2cA5kW5V3FJUcfHn
w1IdYIg2Wxg7yHcQZemFQg==
-----END CERTIFICATE-----
"""
        private const val GOOGLE_ROOT_2025 = """
-----BEGIN CERTIFICATE-----
MIICIjCCAaigAwIBAgIRAISp0Cl7DrWK5/8OgN52BgUwCgYIKoZIzj0EAwMwUjEc
MBoGA1UEAwwTS2V5IEF0dGVzdGF0aW9uIENBMTEQMA4GA1UECwwHQW5kcm9pZDET
MBEGA1UECgwKR29vZ2xlIExMQzELMAkGA1UEBhMCVVMwHhcNMjUwNzE3MjIzMjE4
WhcNMzUwNzE1MjIzMjE4WjBSMRwwGgYDVQQDDBNLZXkgQXR0ZXN0YXRpb24gQ0Ex
MRAwDgYDVQQLDAdBbmRyb2lkMRMwEQYDVQQKDApHb29nbGUgTExDMQswCQYDVQQG
EwJVUzB2MBAGByqGSM49AgEGBSuBBAAiA2IABCPaI3FO3z5bBQo8cuiEas4HjqCt
G/mLFfRT0MsIssPBEEU5Cfbt6sH5yOAxqEi5QagpU1yX4HwnGb7OtBYpDTB57uH5
Eczm34A5FNijV3s0/f0UPl7zbJcTx6xwqMIRq6NCMEAwDwYDVR0TAQH/BAUwAwEB
/zAOBgNVHQ8BAf8EBAMCAQYwHQYDVR0OBBYEFFIyuyz7RkOb3NaBqQ5lZuA0QepA
MAoGCCqGSM49BAMDA2gAMGUCMETfjPO/HwqReR2CS7p0ZWoD/LHs6hDi422opifH
EUaYLxwGlT9SLdjkVpz0UUOR5wIxAIoGyxGKRHVTpqpGRFiJtQEOOTp/+s1GcxeY
uR2zh/80lQyu9vAFCj6E4AXc+osmRg==
-----END CERTIFICATE-----
"""
    }
}

/** The app signing certificate is available before generating the Android Keystore key. */
object AttestationChallenge {
    fun fromAppSigningKeys(packageName: String, publicKeySha256Hex: Collection<String>): ByteArray {
        require(packageName.isNotBlank() && publicKeySha256Hex.isNotEmpty()) { "APP_IDENTITY_REQUIRED" }
        val normalized = publicKeySha256Hex.map { it.lowercase() }.sorted().joinToString(",")
        val payload = "public-phone-node-attestation-v1\n$packageName\n$normalized".toByteArray(Charsets.UTF_8)
        return MessageDigest.getInstance("SHA-256").digest(payload)
    }
}
