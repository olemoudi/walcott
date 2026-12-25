package es.makensi.android.walcott.enrollment

import android.annotation.SuppressLint
import android.net.ssl.SSLSockets
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * An adb client that talks to THIS phone's own adbd over wireless debugging: pairs with the six
 * digits Settings shows, connects, and runs shell commands as the `shell` user — which is what may
 * make an app Device Owner on a phone whose setup wizard has no QR reader, without a computer.
 *
 * The key pair exists only in memory, for one enrollment: nothing here is written to disk, and
 * once Walcott is Device Owner it switches wireless debugging off.
 *
 * Android 12 and newer: the TLS exporter the pairing needs is public API from 31. A device on
 * Android 11 has wireless debugging but would need a TLS library of our own; it uses a computer.
 *
 * Server certificates are not checked, as adb itself does not check them: the pairing is
 * authenticated by SPAKE2 over the digits and the TLS channel's exported keying material, and the
 * connection afterwards by adbd recognising the key that pairing registered.
 */
@androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.S) // SSLSockets.exportKeyingMaterial
internal class AdbSelfClient(
    private val keys: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair(),
    private val name: String = "walcott@enrollment",
) {
    private val certificate: X509Certificate = CertificateFactory.getInstance("X.509")
        .generateCertificate(ByteArrayInputStream(AdbWire.selfSignedCertificate(keys, "Walcott"))) as X509Certificate

    private val tls: SSLContext = SSLContext.getInstance("TLSv1.3").apply {
        init(arrayOf(SingleKeyManager()), arrayOf(AnyServer), null)
    }

    /** Pairs with the pairing service at [host]:[port] using the [code] Settings shows. Throws on failure. */
    fun pair(host: String, port: Int, code: String) {
        (tls.socketFactory.createSocket(host, port) as SSLSocket).use { socket ->
            socket.soTimeout = TIMEOUT_MS
            socket.enabledProtocols = arrayOf("TLSv1.3")
            socket.startHandshake()
            val exported = SSLSockets.exportKeyingMaterial(socket, AdbWire.EXPORTED_KEY_LABEL, null, AdbWire.EXPORTED_KEY_SIZE)
                ?: throw PairingRefused("TLS gave no keying material")
            val spake = Spake2(Spake2.Role.ALICE, AdbWire.CLIENT_NAME, AdbWire.SERVER_NAME)
            val out = socket.outputStream
            val input = socket.inputStream

            val message = spake.generateMessage(code.toByteArray(Charsets.US_ASCII) + exported)
            out.write(AdbWire.pairingHeader(AdbWire.PAIRING_SPAKE2_MSG, message.size) + message)
            out.flush()
            val key = spake.processMessage(AdbWire.readPairingPacket(input, AdbWire.PAIRING_SPAKE2_MSG))
                ?: throw PairingRefused("the phone's pairing message was not a point")

            val cipher = AdbWire.PairingCipher(key)
            val sealed = cipher.encrypt(AdbWire.peerInfo(AdbWire.adbPublicKey(keys.public as RSAPublicKey, name)))
            out.write(AdbWire.pairingHeader(AdbWire.PAIRING_PEER_INFO, sealed.size) + sealed)
            out.flush()
            // A wrong code shows up here: the phone's answer does not open under our key (or the
            // phone just hangs up).
            val theirs = runCatching { AdbWire.readPairingPacket(input, AdbWire.PAIRING_PEER_INFO) }
                .getOrElse { throw PairingRefused("the phone closed the pairing (wrong code?)") }
            runCatching { cipher.decrypt(theirs) }.getOrElse { throw PairingRefused("wrong code") }
        }
    }

    /**
     * Runs [command] through adbd at [host]:[port] (the connect service) and returns its output.
     * [quietMs] is how long the command may go without printing anything before it is given up on.
     */
    fun shell(host: String, port: Int, command: String, quietMs: Int = TIMEOUT_MS): String {
        Socket().use { plain ->
            plain.connect(InetSocketAddress(host, port), TIMEOUT_MS)
            plain.soTimeout = quietMs
            plain.outputStream.write(
                AdbWire.encode(AdbWire.Packet(AdbWire.A_CNXN, AdbWire.A_VERSION, AdbWire.MAX_PAYLOAD, "host::features=cmd".toByteArray())),
            )
            val first = AdbWire.readPacket(plain.inputStream)
            check(first.command == AdbWire.A_STLS) { "adbd did not ask for TLS (0x${first.command.toString(16)})" }
            plain.outputStream.write(AdbWire.encode(AdbWire.Packet(AdbWire.A_STLS, AdbWire.A_STLS_VERSION, 0)))

            val socket = tls.socketFactory.createSocket(plain, host, port, true) as SSLSocket
            socket.use {
                socket.useClientMode = true
                socket.enabledProtocols = arrayOf("TLSv1.3")
                socket.startHandshake()
                val input = socket.inputStream
                val out = socket.outputStream
                val connected = AdbWire.readPacket(input)
                check(connected.command == AdbWire.A_CNXN) { "adbd refused this key (0x${connected.command.toString(16)})" }

                val localId = 1
                out.write(AdbWire.encode(AdbWire.Packet(AdbWire.A_OPEN, localId, 0, "shell:$command\u0000".toByteArray())))
                val output = ByteArrayOutputStream()
                while (true) {
                    val packet = AdbWire.readPacket(input)
                    when (packet.command) {
                        AdbWire.A_OKAY -> Unit
                        AdbWire.A_WRTE -> {
                            output.write(packet.payload)
                            out.write(AdbWire.encode(AdbWire.Packet(AdbWire.A_OKAY, localId, packet.arg0)))
                        }
                        AdbWire.A_CLSE -> {
                            out.write(AdbWire.encode(AdbWire.Packet(AdbWire.A_CLSE, localId, packet.arg0)))
                            return output.toString(Charsets.UTF_8.name())
                        }
                        else -> error("unexpected adb packet 0x${packet.command.toString(16)}")
                    }
                }
            }
        }
    }

    class PairingRefused(message: String) : Exception(message)

    private inner class SingleKeyManager : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        override fun getCertificateChain(alias: String?): Array<X509Certificate> = arrayOf(certificate)
        override fun getPrivateKey(alias: String?): PrivateKey = keys.private
    }

    /** adbd's certificate is never checked, by adb either: see the class comment. */
    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private object AnyServer : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private companion object {
        const val ALIAS = "adb"
        const val TIMEOUT_MS = 15_000
    }
}
