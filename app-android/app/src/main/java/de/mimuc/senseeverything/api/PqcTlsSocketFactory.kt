package de.mimuc.senseeverything.api

import org.conscrypt.Conscrypt
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.Provider
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory

/**
 * Post-quantum hybrid TLS SSLSocketFactory backed by bundled Conscrypt (BoringSSL).
 *
 * Prefers BSI TR-02102-2 / RFC 10024 hybrid key exchange (X25519MLKEM768) over TLS 1.3,
 * while keeping classical key exchange and TLS 1.2 as fallback so the app can roll out
 * independently of the server's PQC upgrade. Once the server enforces strict PQC TLS 1.3,
 * connections automatically negotiate X25519MLKEM768.
 */
class PqcTlsSocketFactory internal constructor(
    private val delegate: SSLSocketFactory
) : SSLSocketFactory() {

    companion object {
        val ENABLED_PROTOCOLS: Array<String> = arrayOf("TLSv1.3", "TLSv1.2")
        val PREFERRED_NAMED_GROUPS: Array<String> = arrayOf(
            "X25519MLKEM768",
            "X25519",
            "secp256r1",
            "secp384r1"
        )

        private val conscryptProvider: Provider by lazy { Conscrypt.newProvider() }

        @JvmStatic
        @JvmOverloads
        fun create(trustManagers: Array<TrustManager>? = null): SSLSocketFactory {
            val resolvedTrustManagers = trustManagers ?: defaultTrustManagers()
            val sslContext = SSLContext.getInstance("TLS", conscryptProvider)
            sslContext.init(null, resolvedTrustManagers, null)
            return PqcTlsSocketFactory(sslContext.socketFactory)
        }

        private fun defaultTrustManagers(): Array<TrustManager> {
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(null as KeyStore?)
            return tmf.trustManagers
        }
    }

    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    override fun createSocket(): Socket = configure(delegate.createSocket())

    override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
        configure(delegate.createSocket(s, host, port, autoClose))

    override fun createSocket(host: String, port: Int): Socket =
        configure(delegate.createSocket(host, port))

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        configure(delegate.createSocket(host, port, localHost, localPort))

    override fun createSocket(host: InetAddress, port: Int): Socket =
        configure(delegate.createSocket(host, port))

    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress,
        localPort: Int
    ): Socket = configure(delegate.createSocket(address, port, localAddress, localPort))

    private fun configure(socket: Socket): Socket {
        if (socket is SSLSocket) {
            socket.enabledProtocols = ENABLED_PROTOCOLS
            Conscrypt.setNamedGroups(socket, PREFERRED_NAMED_GROUPS)
        }
        return socket
    }
}
