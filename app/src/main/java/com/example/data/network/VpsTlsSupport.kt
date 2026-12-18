package com.example.data.network

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.example.diagnostics.DiagnosticsSanitizer
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Locale
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLProtocolException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager
import okhttp3.Call
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

data class ClassifiedTransportFailure(
    val errorCode: String,
    val userFacingMessage: String,
    val retryable: Boolean,
    val isTlsFailure: Boolean
)

/**
 * Host-scoped Trust-On-First-Use (TOFU) TLS Certificate Pinning + SSL Handshake Diagnostics.
 *
 * Why this is needed for self-hosted Oracle VPS + sslip.io deployments:
 * - Auto-generated `*.sslip.io` URLs (such as Coolify / Dokploy / Traefik / Caddy) frequently hit
 *   Let's Encrypt's global 50-certs/week limit on `sslip.io`, causing the proxy to serve a
 *   self-signed / default proxy certificate (`TRAEFIK DEFAULT CERT` or Caddy internal CA) or abort TLS.
 * - System CA validation is always attempted FIRST.
 * - Only when [allowSelfSignedTofu] is enabled AND the connection targets the exact configured
 *   [configuredVpsHost], the server's leaf certificate SHA-256 fingerprint is pinned on first use
 *   and strictly verified on every subsequent REST, WebSocket (`wss://`), and Media3 video stream connection.
 */
class VpsTlsPolicyController(
    private val onCertificatePinned: ((host: String, sha256Fingerprint: String) -> Unit)? = null
) {
    private val systemTrustManager: X509TrustManager = createSystemTrustManager()
    private val defaultHostnameVerifier: HostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()

    @Volatile
    var configuredVpsHost: String = ""
        private set

    @Volatile
    var allowSelfSignedTofu: Boolean = true
        private set

    @Volatile
    var pinnedCertSha256: String = ""
        private set

    fun updatePolicy(
        vpsBaseUrl: String,
        allowSelfSigned: Boolean,
        existingPinnedSha256: String
    ) {
        val extractedHost = extractHost(vpsBaseUrl)
        val hostChanged = extractedHost.isNotBlank() &&
            configuredVpsHost.isNotBlank() &&
            !extractedHost.equals(configuredVpsHost, ignoreCase = true)
        configuredVpsHost = extractedHost
        allowSelfSignedTofu = allowSelfSigned
        pinnedCertSha256 = if (hostChanged) "" else existingPinnedSha256.trim()
    }

    fun clearPinnedCertificate() {
        pinnedCertSha256 = ""
    }

    val trustManager: X509ExtendedTrustManager = object : X509ExtendedTrustManager() {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            systemTrustManager.checkClientTrusted(chain, authType)
        }

        override fun checkClientTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
            socket: Socket?
        ) {
            systemTrustManager.checkClientTrusted(chain, authType)
        }

        override fun checkClientTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
            engine: SSLEngine?
        ) {
            systemTrustManager.checkClientTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            verifyServerChainWithHostScopedTofu(chain, authType, peerHost = null)
        }

        override fun checkServerTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
            socket: Socket?
        ) {
            val sniHost = (socket as? SSLSocket)
                ?.sslParameters
                ?.serverNames
                ?.filterIsInstance<SNIHostName>()
                ?.firstOrNull()
                ?.asciiName
                ?: socket?.inetAddress?.hostName
            verifyServerChainWithHostScopedTofu(chain, authType, peerHost = sniHost)
        }

        override fun checkServerTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
            engine: SSLEngine?
        ) {
            verifyServerChainWithHostScopedTofu(chain, authType, peerHost = engine?.peerHost)
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = systemTrustManager.acceptedIssuers
    }

    val hostnameVerifier: HostnameVerifier = HostnameVerifier { hostname, session ->
        if (defaultHostnameVerifier.verify(hostname, session)) {
            return@HostnameVerifier true
        }
        val expectedHost = configuredVpsHost
        if (!allowSelfSignedTofu || expectedHost.isBlank() || !hostname.equals(expectedHost, ignoreCase = true)) {
            return@HostnameVerifier false
        }
        val leaf = runCatching {
            session.peerCertificates?.firstOrNull() as? X509Certificate
        }.getOrNull() ?: return@HostnameVerifier false

        verifyOrEstablishTofuPin(expectedHost, leaf)
    }

    private fun verifyServerChainWithHostScopedTofu(
        chain: Array<out X509Certificate>?,
        authType: String?,
        peerHost: String?
    ) {
        if (chain.isNullOrEmpty()) {
            throw CertificateException("Empty server X509 certificate chain")
        }
        try {
            systemTrustManager.checkServerTrusted(chain, authType)
            return
        } catch (systemCertErr: CertificateException) {
            val expectedHost = configuredVpsHost
            val hostMatches = expectedHost.isNotBlank() &&
                (peerHost.isNullOrBlank() || peerHost.equals(expectedHost, ignoreCase = true))
            if (!allowSelfSignedTofu || !hostMatches) {
                throw systemCertErr
            }
            val leaf = chain[0]
            if (!verifyOrEstablishTofuPin(expectedHost, leaf)) {
                throw CertificateException(
                    "SSL_PIN_MISMATCH: Server certificate SHA-256 changed from pinned fingerprint for $expectedHost"
                )
            }
        }
    }

    @Synchronized
    private fun verifyOrEstablishTofuPin(host: String, leaf: X509Certificate): Boolean {
        val fingerprint = sha256Fingerprint(leaf)
        val currentPin = pinnedCertSha256
        return if (currentPin.isBlank()) {
            pinnedCertSha256 = fingerprint
            onCertificatePinned?.invoke(host, fingerprint)
            true
        } else {
            currentPin.equals(fingerprint, ignoreCase = true)
        }
    }

    fun createSslSocketFactory(): SSLSocketFactory {
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
        return sslContext.socketFactory
    }

    fun applyToOkHttpBuilder(builder: OkHttpClient.Builder): OkHttpClient.Builder {
        return builder
            .sslSocketFactory(createSslSocketFactory(), trustManager)
            .hostnameVerifier(hostnameVerifier)
            .connectionSpecs(
                listOf(
                    ConnectionSpec.MODERN_TLS,
                    ConnectionSpec.COMPATIBLE_TLS,
                    ConnectionSpec.CLEARTEXT
                )
            )
    }

    companion object {
        fun extractHost(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isBlank()) return ""
            val withScheme = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
                trimmed
            } else {
                "https://$trimmed"
            }
            return runCatching {
                java.net.URI(withScheme).host?.lowercase(Locale.US).orEmpty()
            }.getOrDefault("")
        }

        fun isSslipStyleDomain(rawUrl: String): Boolean {
            val h = extractHost(rawUrl)
            return h.endsWith(".sslip.io") || h.endsWith(".nip.io") || h.endsWith(".traefik.me")
        }

        fun sha256Fingerprint(cert: X509Certificate): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
            return digest.joinToString(":") { byte -> "%02X".format(Locale.US, byte) }
        }

        private fun createSystemTrustManager(): X509TrustManager {
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(null as KeyStore?)
            return tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        }

        fun classifyTransportException(throwable: Throwable): ClassifiedTransportFailure {
            val fullChainMessages = buildString {
                var cur: Throwable? = throwable
                var depth = 0
                while (cur != null && depth < 6) {
                    append(cur::class.java.simpleName).append(": ").append(cur.message.orEmpty()).append(" | ")
                    cur = cur.cause
                    depth++
                }
            }

            if (fullChainMessages.contains("SSL_PIN_MISMATCH", ignoreCase = true)) {
                return ClassifiedTransportFailure(
                    errorCode = "SSL_PIN_MISMATCH",
                    userFacingMessage = "VPS SSL certificate changed since it was pinned. Tap 'Reset Certificate Pin' in Pair & VPS Setup if you updated your server certificate.",
                    retryable = false,
                    isTlsFailure = true
                )
            }

            if (throwable is SSLPeerUnverifiedException ||
                fullChainMessages.contains("Hostname", ignoreCase = true) &&
                fullChainMessages.contains("not verified", ignoreCase = true)
            ) {
                return ClassifiedTransportFailure(
                    errorCode = "SSL_HOSTNAME_MISMATCH",
                    userFacingMessage = "SSL certificate hostname mismatch (proxy likely served a default self-signed cert on sslip.io). Turn ON 'Trust Self-Signed / sslip.io Certificate' in VPS Setup or enable ZeroSSL on your VPS.",
                    retryable = false,
                    isTlsFailure = true
                )
            }

            val hasCertPathError = hasCause<CertPathValidatorException>(throwable) ||
                hasCause<CertificateException>(throwable) ||
                fullChainMessages.contains("Trust anchor", ignoreCase = true) ||
                fullChainMessages.contains("Chain validation failed", ignoreCase = true)

            if (hasCertPathError) {
                return ClassifiedTransportFailure(
                    errorCode = "SSL_CERT_UNTRUSTED",
                    userFacingMessage = "Untrusted or self-signed SSL certificate on VPS (Let's Encrypt often rate-limits sslip.io). Enable 'Trust Self-Signed / sslip.io Certificate' in VPS Setup or use ZeroSSL/Caddy on your VPS.",
                    retryable = false,
                    isTlsFailure = true
                )
            }

            if (throwable is SSLHandshakeException ||
                throwable is SSLProtocolException ||
                throwable is SSLException
            ) {
                val terminatedOrPlainHttp = fullChainMessages.contains("terminated the handshake", ignoreCase = true) ||
                    fullChainMessages.contains("WRONG_VERSION_NUMBER", ignoreCase = true) ||
                    fullChainMessages.contains("Connection reset", ignoreCase = true) ||
                    hasCause<EOFException>(throwable)

                return if (terminatedOrPlainHttp) {
                    ClassifiedTransportFailure(
                        errorCode = "SSL_HANDSHAKE_ABORTED",
                        userFacingMessage = "VPS closed the HTTPS/TLS handshake on port 443. Either HTTPS is not enabled on your sslip.io proxy router yet (try http:// or configure Caddy/ZeroSSL) or Oracle Cloud VCN / Ubuntu iptables blocks TCP 443 & 80.",
                        retryable = true,
                        isTlsFailure = true
                    )
                } else {
                    ClassifiedTransportFailure(
                        errorCode = "SSL_HANDSHAKE_FAILED",
                        userFacingMessage = "TLS handshake failed (${DiagnosticsSanitizer.sanitizeThrowable(throwable)}). Enable 'Trust Self-Signed / sslip.io Certificate' or verify port 443 TLS on your Oracle VPS.",
                        retryable = false,
                        isTlsFailure = true
                    )
                }
            }

            return ClassifiedTransportFailure(
                errorCode = "NETWORK_IO_ERROR",
                userFacingMessage = DiagnosticsSanitizer.sanitizeThrowable(throwable),
                retryable = true,
                isTlsFailure = false
            )
        }

        private inline fun <reified T : Throwable> hasCause(root: Throwable): Boolean {
            var cur: Throwable? = root
            var depth = 0
            while (cur != null && depth < 7) {
                if (cur is T) return true
                cur = cur.cause
                depth++
            }
            return false
        }
    }
}

/**
 * Media3 ExoPlayer DataSource backed directly by our shared [OkHttpClient] so that
 * HTTP 206 Range VPS movie streaming inherits the exact same TLS 1.2/1.3 ConnectionSpecs
 * and host-scoped TOFU SHA-256 certificate pin as REST and WebSocket signaling.
 */
@OptIn(UnstableApi::class)
class OkHttpMedia3DataSource(
    private val callFactory: Call.Factory,
    private val defaultHeadersProvider: () -> Map<String, String>
) : BaseDataSource(/* isNetwork = */ true) {

    private var response: Response? = null
    private var responseStream: InputStream? = null
    private var opened = false
    private var bytesToRead: Long = 0L
    private var bytesRead: Long = 0L

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val reqBuilder = Request.Builder().url(dataSpec.uri.toString())

        for ((k, v) in defaultHeadersProvider()) {
            reqBuilder.header(k, v)
        }
        for ((k, v) in dataSpec.httpRequestHeaders) {
            reqBuilder.header(k, v)
        }

        if (dataSpec.position != 0L || dataSpec.length != C.LENGTH_UNSET.toLong()) {
            val rangeEnd = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                (dataSpec.position + dataSpec.length - 1).toString()
            } else {
                ""
            }
            reqBuilder.header("Range", "bytes=${dataSpec.position}-$rangeEnd")
        }

        val executedResponse = try {
            callFactory.newCall(reqBuilder.get().build()).execute()
        } catch (io: IOException) {
            throw HttpDataSource.HttpDataSourceException.createForIOException(
                io,
                dataSpec,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN
            )
        }

        response = executedResponse
        val body = executedResponse.body
        if (!executedResponse.isSuccessful || body == null) {
            val code = executedResponse.code
            closeQuietly()
            if (code == 416) {
                throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            }
            throw HttpDataSource.InvalidResponseCodeException(
                code,
                executedResponse.message,
                null,
                emptyMap(),
                dataSpec,
                ByteArray(0)
            )
        }

        val stream = body.byteStream()
        responseStream = stream

        // If server returned 200 instead of 206 while position > 0, skip requested prefix
        if (executedResponse.code == 200 && dataSpec.position > 0L) {
            var remainingSkip = dataSpec.position
            while (remainingSkip > 0L) {
                val skipped = stream.skip(remainingSkip)
                if (skipped <= 0L) break
                remainingSkip -= skipped
            }
        }

        bytesToRead = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            dataSpec.length
        } else {
            val contentLen = body.contentLength()
            if (contentLen != -1L) contentLen else C.LENGTH_UNSET.toLong()
        }
        bytesRead = 0L
        opened = true
        transferStarted(dataSpec)
        return bytesToRead
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesToRead != C.LENGTH_UNSET.toLong()) {
            val bytesRemaining = bytesToRead - bytesRead
            if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        }
        val stream = responseStream ?: return C.RESULT_END_OF_INPUT
        val maxRead = if (bytesToRead == C.LENGTH_UNSET.toLong()) {
            length
        } else {
            minOf(length.toLong(), bytesToRead - bytesRead).toInt()
        }
        val readCount = try {
            stream.read(buffer, offset, maxRead)
        } catch (io: IOException) {
            throw DataSourceException(io, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        }
        if (readCount == -1) {
            return C.RESULT_END_OF_INPUT
        }
        bytesRead += readCount
        bytesTransferred(readCount)
        return readCount
    }

    override fun getUri(): Uri? = response?.request?.url?.toString()?.let { Uri.parse(it) }

    override fun close() {
        if (opened) {
            opened = false
            transferEnded()
        }
        closeQuietly()
    }

    private fun closeQuietly() {
        try {
            responseStream?.close()
        } catch (_: IOException) {
        }
        responseStream = null
        response?.close()
        response = null
    }

    class Factory(
        private val callFactory: Call.Factory,
        private val defaultHeadersProvider: () -> Map<String, String>
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            OkHttpMedia3DataSource(callFactory, defaultHeadersProvider)
    }
}
