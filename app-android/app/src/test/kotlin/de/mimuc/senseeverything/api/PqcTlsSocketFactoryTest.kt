package de.mimuc.senseeverything.api

import org.conscrypt.Conscrypt
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.io.File
import java.security.KeyStore
import java.util.concurrent.Executors
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

class PqcTlsSocketFactoryTest {

    companion object {
        private val serverProvider = Conscrypt.newProvider()
        private lateinit var keyStore: KeyStore
        private const val KEYSTORE_PASSWORD = "changeit"

        @JvmStatic
        @BeforeAll
        fun generateTestKeyStore() {
            val keystoreFile = File.createTempFile("pqc-tls-test", ".p12")
            keystoreFile.delete()
            keystoreFile.deleteOnExit()

            val keytool = File(System.getProperty("java.home"), "bin/keytool").absolutePath
            val process = ProcessBuilder(
                keytool,
                "-genkeypair",
                "-alias", "localhost",
                "-keyalg", "EC",
                "-groupname", "secp256r1",
                "-sigalg", "SHA256withECDSA",
                "-validity", "1",
                "-dname", "CN=localhost",
                "-storetype", "PKCS12",
                "-keystore", keystoreFile.absolutePath,
                "-storepass", KEYSTORE_PASSWORD,
                "-keypass", KEYSTORE_PASSWORD
            ).redirectErrorStream(true).start()

            val output = process.inputStream.bufferedReader().readText()
            assertEquals(0, process.waitFor(), "keytool failed: $output")

            keyStore = KeyStore.getInstance("PKCS12").apply {
                keystoreFile.inputStream().use { load(it, KEYSTORE_PASSWORD.toCharArray()) }
            }
        }
    }

    private fun testTrustManagers() =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore)
        }.trustManagers

    private fun createServerContext(): SSLContext {
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, KEYSTORE_PASSWORD.toCharArray())
        }
        return SSLContext.getInstance("TLS", serverProvider).apply {
            init(kmf.keyManagers, null, null)
        }
    }

    private fun withTestServer(
        protocols: Array<String>,
        namedGroups: Array<String>?,
        block: (port: Int) -> Unit
    ) {
        val serverSocket = (createServerContext().serverSocketFactory.createServerSocket(0) as SSLServerSocket).apply {
            enabledProtocols = protocols
        }
        val executor = Executors.newSingleThreadExecutor()
        val serverFuture = executor.submit {
            try {
                (serverSocket.accept() as SSLSocket).use { peer ->
                    if (namedGroups != null) {
                        Conscrypt.setNamedGroups(peer, namedGroups)
                    }
                    peer.startHandshake()
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        try {
            block(serverSocket.localPort)
        } finally {
            serverSocket.close()
            serverFuture.cancel(true)
            executor.shutdownNow()
        }
    }

    @Test
    fun configuredSocketEnablesTls13WithTls12Fallback() {
        val factory = PqcTlsSocketFactory.create(testTrustManagers())
        (factory.createSocket() as SSLSocket).use { socket ->
            assertArrayEquals(arrayOf("TLSv1.3", "TLSv1.2"), socket.enabledProtocols)
            assertTrue(Conscrypt.isConscrypt(socket))
        }
    }

    @Test
    fun negotiatesBsiHybridX25519Mlkem768AgainstStrictPqcServer() {
        val factory = PqcTlsSocketFactory.create(testTrustManagers())

        withTestServer(
            protocols = arrayOf("TLSv1.3"),
            namedGroups = arrayOf("X25519MLKEM768")
        ) { port ->
            (factory.createSocket("127.0.0.1", port) as SSLSocket).use { client ->
                client.startHandshake()
                assertEquals("TLSv1.3", client.session.protocol)
                assertEquals("X25519MLKEM768", Conscrypt.getGroupName(client))
            }
        }
    }

    @Test
    fun prefersBsiHybridX25519Mlkem768WhenServerSupportsBoth() {
        val factory = PqcTlsSocketFactory.create(testTrustManagers())

        withTestServer(
            protocols = arrayOf("TLSv1.3", "TLSv1.2"),
            namedGroups = arrayOf("X25519MLKEM768", "X25519", "secp256r1")
        ) { port ->
            (factory.createSocket("127.0.0.1", port) as SSLSocket).use { client ->
                client.startHandshake()
                assertEquals("TLSv1.3", client.session.protocol)
                assertEquals("X25519MLKEM768", Conscrypt.getGroupName(client))
            }
        }
    }

    @Test
    fun fallsBackToClassicalTls13Server() {
        val factory = PqcTlsSocketFactory.create(testTrustManagers())

        withTestServer(
            protocols = arrayOf("TLSv1.3"),
            namedGroups = arrayOf("X25519", "secp256r1")
        ) { port ->
            (factory.createSocket("127.0.0.1", port) as SSLSocket).use { client ->
                client.startHandshake()
                assertEquals("TLSv1.3", client.session.protocol)
                assertEquals("X25519", Conscrypt.getGroupName(client))
            }
        }
    }

    @Test
    fun fallsBackToTls12Server() {
        val factory = PqcTlsSocketFactory.create(testTrustManagers())

        withTestServer(
            protocols = arrayOf("TLSv1.2"),
            namedGroups = null
        ) { port ->
            (factory.createSocket("127.0.0.1", port) as SSLSocket).use { client ->
                client.startHandshake()
                assertEquals("TLSv1.2", client.session.protocol)
            }
        }
    }
}
