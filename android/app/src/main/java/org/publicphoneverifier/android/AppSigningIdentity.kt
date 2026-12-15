package org.publicphoneverifier.android

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import org.publicphoneverifier.attestation.AttestationChallenge
import org.publicphoneverifier.attestation.KeyAttestationVerifier
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.security.cert.CertificateFactory

internal data class AppSigningIdentity(
    val packageName: String,
    val certificateDigests: Set<String>,
    val publicKeyDigests: Set<String>,
    val challenge: ByteArray
)

internal object AppSigningIdentityProvider {
    @Suppress("DEPRECATION")
    fun current(context: Context): AppSigningIdentity {
        val packageName = context.packageName
        val info = if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
        } else {
            context.packageManager.getPackageInfo(packageName, if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES)
        }
        val signers = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        val certs = signers?.toList().orEmpty().map { signature ->
            CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(signature.toByteArray()))
                as java.security.cert.X509Certificate
        }
        require(certs.isNotEmpty()) { "APP_SIGNING_CERTIFICATE_UNAVAILABLE" }
        val certificateDigests = certs.map { KeyAttestationVerifier.sha256Hex(it.encoded) }.toSet()
        val publicKeyDigests = certs.map { KeyAttestationVerifier.sha256Hex(it.publicKey.encoded) }.toSet()
        return AppSigningIdentity(packageName, certificateDigests, publicKeyDigests,
            AttestationChallenge.fromAppSigningKeys(packageName, publicKeyDigests))
    }
}
