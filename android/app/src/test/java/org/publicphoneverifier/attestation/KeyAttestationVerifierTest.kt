package org.publicphoneverifier.attestation

import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.ASN1Enumerated
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.DEROctetString
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.DERSet
import org.bouncycastle.asn1.DERTaggedObject
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Security
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Date
import javax.security.auth.x500.X500Principal

class KeyAttestationVerifierTest {
    @Test fun officialGoogleRkpStrongBoxSampleValidatesToPinnedGoogleRoot() {
        val base = fixtureBase()
        val pem = File(base, "google/google-android-key-attestation-SB_EC_RKP.pem").readBytes()
        val certificates = CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(pem))
            .map { it as X509Certificate }
        val packageName = "com.google.android.attestation"
        val signatureDigest = Base64.getDecoder().decode("EDk47kU35Z6O55L2VFBPuDRvxrNG0LvEQV/DOfz8jsE=").toHex()
        val challenge = Base64.getDecoder().decode("N2NjYWMxZWEtNDg0NS00ODJlLTg1OGQtZjZmYTlhYThjMjk1")
        val leaf = certificates.first()

        val result = KeyAttestationVerifier().verify(
            certificates.map { it.encoded }, challenge, packageName, setOf(signatureDigest),
            KeyAttestationVerifier.sha256Hex(leaf.publicKey.encoded), emptySet(), whenIssued(certificates)
        )
        assertEquals(AttestationGrade.HARDWARE_ATTESTED, result.grade)
        assertEquals("StrongBox", result.securityLevel)
        assertEquals("VERIFIED", result.verifiedBootState)
    }

    @Test fun rejectsAChainWhoseRootIsNotInTheGoogleTrustSet() {
        val sample = googleStrongBoxSample()
        val result = KeyAttestationVerifier(emptyList()).verify(
            sample.chain, sample.challenge, sample.packageName, setOf(sample.appSignatureDigest),
            sample.nodePublicKeyDigest, emptySet()
        )
        assertEquals(AttestationGrade.FAILURE, result.grade)
        assertEquals("GOOGLE_ATTESTATION_ROOT_NOT_FOUND", result.reason)
    }

    @Test fun rejectsChallengeMismatch() {
        val sample = googleStrongBoxSample()
        val result = KeyAttestationVerifier().verify(
            sample.chain, "wrong-challenge".toByteArray(), sample.packageName,
            setOf(sample.appSignatureDigest), sample.nodePublicKeyDigest, emptySet()
        )
        assertEquals(AttestationGrade.FAILURE, result.grade)
        assertEquals("ATTESTATION_CHALLENGE_MISMATCH", result.reason)
    }

    @Test fun reportsSoftwareSecurityLevelAsSoftwareOnly() {
        val provider = BouncyCastleProvider()
        Security.addProvider(provider)
        val key = KeyPairGenerator.getInstance("EC", provider).apply { initialize(256) }.generateKeyPair()
        val packageName = "example.software.only"
        val appCertDigestBytes = ByteArray(32) { (it + 1).toByte() }
        val appCertDigest = appCertDigestBytes.toHex()
        val challenge = "software-test-challenge".toByteArray()
        val packageInfo = DERSequence(arrayOf<ASN1Encodable>(DEROctetString(packageName.toByteArray()), ASN1Integer(1)))
        val appId = DERSequence(arrayOf<ASN1Encodable>(DERSet(arrayOf<ASN1Encodable>(packageInfo)), DERSet(arrayOf<ASN1Encodable>(DEROctetString(appCertDigestBytes)))))
        val software = DERSequence(arrayOf<ASN1Encodable>(DERTaggedObject(true, 709, DEROctetString(appId.encoded))))
        val hardware = DERSequence()
        val description = DERSequence(arrayOf<ASN1Encodable>(
            ASN1Integer(4), ASN1Enumerated(0), ASN1Integer(4), ASN1Enumerated(0),
            DEROctetString(challenge), DEROctetString(ByteArray(0)), software, hardware
        ))
        val now = System.currentTimeMillis()
        val subject = X500Principal("CN=software-test")
        val builder = JcaX509v3CertificateBuilder(subject, BigInteger.valueOf(7), Date(now - 60_000), Date(now + 60_000), subject, key.public)
        builder.addExtension(org.bouncycastle.asn1.ASN1ObjectIdentifier(KeyAttestationVerifier.KEY_ATTESTATION_OID), false, description)
        val signer = JcaContentSignerBuilder("SHA256withECDSA").setProvider(provider).build(key.private)
        val certificate = JcaX509CertificateConverter().setProvider(provider).getCertificate(builder.build(signer))

        val result = KeyAttestationVerifier().verify(
            listOf(certificate.encoded), challenge, packageName, setOf(appCertDigest),
            KeyAttestationVerifier.sha256Hex(key.public.encoded), emptySet()
        )
        assertEquals(AttestationGrade.SOFTWARE_ONLY, result.grade)
        assertEquals("SOFTWARE_SECURITY_LEVEL", result.reason)
    }

    @Test fun rejectsUnlockedOrUnverifiedBootFromOfficialGoogleSample() {
        val base = fixtureBase()
        val pem = File(base, "google/google-android-key-attestation-SB_RSA_NONE.pem").readBytes()
        val certificates = CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(pem)).map { it as X509Certificate }
        val result = KeyAttestationVerifier().verify(certificates.map { it.encoded },
            Base64.getDecoder().decode("Y2hhbGxlbmdl"),
            "com.google.wireless.android.security.attestationverifier.collector",
            setOf(Base64.getDecoder().decode("EDk47kU35Z6O55L2VFBPuDRvxrNG0LvEQV/DOfz8jsE=").toHex()),
            KeyAttestationVerifier.sha256Hex(certificates.first().publicKey.encoded), emptySet(), whenIssued(certificates))
        assertEquals(AttestationGrade.FAILURE, result.grade)
        assertEquals("VERIFIED_BOOT_REQUIRED", result.reason)
    }

    @Test fun appChallengeIncludesPackageAndAppSigningPublicKeyHash() {
        val hash = "ab".repeat(32)
        val first = AttestationChallenge.fromAppSigningKeys("example.app", listOf(hash))
        assertEquals(first.toList(), AttestationChallenge.fromAppSigningKeys("example.app", listOf(hash)).toList())
        assertNotEquals(first.toList(), AttestationChallenge.fromAppSigningKeys("other.app", listOf(hash)).toList())
        assertNotEquals(first.toList(), AttestationChallenge.fromAppSigningKeys("example.app", listOf("cd".repeat(32))).toList())
    }

    /** Google's samples use short-lived certificates, so they are judged at their own time of issue. */
    private fun whenIssued(chain: List<X509Certificate>) = chain.maxOf { it.notBefore.time } + 60_000

    @Test fun rejectsTheOfficialSampleOnceItsCertificatesHaveExpired() {
        val s = googleStrongBoxSample()
        val result = KeyAttestationVerifier().verify(s.chain, s.challenge, s.packageName, setOf(s.appSignatureDigest), s.nodePublicKeyDigest, emptySet(), 4_000_000_000_000L)
        assertEquals(AttestationGrade.FAILURE, result.grade)
        assertTrue(result.reason, result.reason.contains("expired", ignoreCase = true))
    }

    private data class Sample(val chain: List<ByteArray>, val challenge: ByteArray, val packageName: String,
        val appSignatureDigest: String, val nodePublicKeyDigest: String)

    private fun googleStrongBoxSample(): Sample {
        val base = fixtureBase()
        val pem = File(base, "google/google-android-key-attestation-SB_EC_RKP.pem").readBytes()
        val chain = CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(pem)).map { it as X509Certificate }
        return Sample(chain.map { it.encoded }, Base64.getDecoder().decode("N2NjYWMxZWEtNDg0NS00ODJlLTg1OGQtZjZmYTlhYThjMjk1"),
            "com.google.android.attestation",
            Base64.getDecoder().decode("EDk47kU35Z6O55L2VFBPuDRvxrNG0LvEQV/DOfz8jsE=").toHex(),
            KeyAttestationVerifier.sha256Hex(chain.first().publicKey.encoded))
    }

    private fun fixtureBase(): File {
        val configured = System.getProperty("attestation.testResources")
        return if (configured != null) File(configured) else File("src/test/resources")
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it.toInt() and 255) }
}
