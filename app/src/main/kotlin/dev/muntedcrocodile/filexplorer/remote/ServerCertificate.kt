// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import java.security.GeneralSecurityException
import java.security.cert.CertPathBuilderException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.PKIXReason
import java.security.cert.X509Certificate
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.X509TrustManager

/**
 * Why a server's certificate was refused. This only explains a refusal and decides nothing. Texts of
 * exceptions may quote the certificate, which the server chose, so none of them is ever shown.
 */
internal enum class CertificateProblem {
    HOST, EXPIRED, NOT_YET_VALID, NOT_LOGGED, SELF_SIGNED, UNKNOWN_ISSUER, OTHER;

    /** [ownAuthority] means that the connection has a private certificate authority. */
    fun text(host: String, ownAuthority: Boolean): String = when (this) {
        HOST -> "The server's certificate does not match the address $host. Use an address that the certificate was made for, " +
            "or give the server a certificate for this address."
        EXPIRED -> "The server's certificate has expired. Renew it on the server. If it is still valid, check the date of this phone."
        NOT_YET_VALID -> "The server's certificate is not valid yet. Check the date of this phone and of the server."
        NOT_LOGGED -> "The server's certificate is not in the public logs that Android requires, so Android refuses it. " +
            "Whoever runs the server must get a new certificate from a public authority."
        SELF_SIGNED -> "The server uses a certificate that it signed itself, so nobody else confirms who it is. " +
            "If it is your server, take the certificate from the server itself, otherwise from whoever runs it. " +
            "Compare its fingerprint there before you add it $FIELD."
        UNKNOWN_ISSUER -> "The server's certificate comes from an authority that this phone does not know" +
            if (ownAuthority) ", and not from the one $FIELD. Check that you added the right certificate there."
            else ". If it is your own authority, add its certificate $FIELD. If it is a public one, the server may not send its full certificate chain."
        OTHER -> "Android does not accept the server's certificate. Whoever runs the server must check it."
    }

    companion object {
        private const val FIELD = "under \"Private certificate authority\" in the connection's settings"

        /** Android has no exception of its own for this. The text is in `CertificateTransparency.checkCT` of its TLS library, Conscrypt. */
        private const val NOT_LOGGED_TEXT = "Certificate chain does not conform to required transparency policy"

        /** What [causes] of a failed connection say about the certificate, or null if it was not refused. */
        fun of(causes: List<Throwable>): CertificateProblem? {
            fun says(text: String) = causes.any { it is GeneralSecurityException && it.message.orEmpty().startsWith(text) }
            return when {
                causes.any { it is SSLPeerUnverifiedException } || says("No subject") -> HOST
                causes.any { it is CertificateExpiredException } -> EXPIRED
                causes.any { it is CertificateNotYetValidException } -> NOT_YET_VALID
                says(NOT_LOGGED_TEXT) -> NOT_LOGGED
                causes.any { it is UnknownIssuer && it.selfSigned || it is CertPathValidatorException && it.unknownIssuer && it.chain().selfSigned() } -> SELF_SIGNED
                causes.any { it is UnknownIssuer || it is CertPathBuilderException || it is CertPathValidatorException && it.unknownIssuer } -> UNKNOWN_ISSUER
                causes.any { it is CertificateException || it is CertPathValidatorException } -> OTHER
                else -> null
            }
        }

        private val CertPathValidatorException.unknownIssuer get() =
            reason == PKIXReason.NO_TRUST_ANCHOR || message.orEmpty().startsWith("Trust anchor for certification path not found")

        private fun CertPathValidatorException.chain() = certPath?.certificates.orEmpty().filterIsInstance<X509Certificate>()

        private fun List<X509Certificate>.selfSigned(): Boolean {
            val own = firstOrNull()?.takeIf { it.subjectX500Principal == it.issuerX500Principal } ?: return false
            return try { own.verify(own.publicKey); true } catch (_: GeneralSecurityException) { false }
        }
    }

    /** Neither the phone nor the connection's private certificate authority knows who issued the certificate. */
    private class UnknownIssuer(val selfSigned: Boolean, cause: CertificateException) : CertificateException(cause.message, cause)

    /** Trusts what [system] trusts, and what [own] trusts: the private certificate authority of one connection. */
    class EitherTrustManager(private val system: X509TrustManager, private val own: X509TrustManager) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = system.checkClientTrusted(chain, authType)

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            try {
                system.checkServerTrusted(chain, authType)
            } catch (e: CertificateException) {
                try {
                    own.checkServerTrusted(chain, authType)
                } catch (mine: CertificateException) {
                    // The one that knows the issuer also knows what is wrong.
                    throw listOf(mine, e).firstOrNull { !it.unknown() } ?: UnknownIssuer(chain.toList().selfSigned(), e)
                }
            }
        }

        private fun CertificateException.unknown() =
            of(generateSequence<Throwable>(this) { it.cause }.take(16).toList()).let { it == UNKNOWN_ISSUER || it == SELF_SIGNED }

        override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers + own.acceptedIssuers
    }
}
