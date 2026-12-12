package es.makensi.android.walcott.enrollment

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import es.makensi.android.walcott.debug.DebugLog
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Finds the ports wireless debugging listens on, from what adbd announces over mDNS: the pairing
 * service only while Settings shows "Pair with device", the connect service while wireless
 * debugging is on. Both change every time, and an app cannot read them any other way.
 *
 * Other phones on the same Wi-Fi announce theirs too, so only a service on one of this phone's own
 * addresses counts.
 */
internal object AdbServiceFinder {

    const val PAIRING = "_adb-tls-pairing._tcp"
    const val CONNECT = "_adb-tls-connect._tcp"
    private const val TAG = "AdbServiceFinder"

    @Suppress("DEPRECATION") // resolveService: its replacement is API 34+, and this runs from 30.
    suspend fun port(context: Context, type: String, timeoutMs: Long = 20_000): Int? {
        val nsd = context.getSystemService(NsdManager::class.java) ?: return null
        val found = Channel<Int>(Channel.CONFLATED)
        val mine = ownAddresses()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(service: NsdServiceInfo) {
                nsd.resolveService(service, object : NsdManager.ResolveListener {
                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        val host = resolved.host
                        if (host == null || host.isLoopbackAddress || host in mine) {
                            found.trySend(resolved.port)
                        } else {
                            DebugLog.i(TAG, "ignoring $type on another device")
                        }
                    }

                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                        DebugLog.w(TAG, "could not resolve $type: $errorCode")
                    }
                })
            }

            override fun onServiceLost(service: NsdServiceInfo) = Unit
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                DebugLog.w(TAG, "discovery of $type failed: $errorCode")
                found.close()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
        return try {
            withTimeoutOrNull(timeoutMs) { found.receiveCatching().getOrNull() }
        } finally {
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
    }

    private fun ownAddresses(): Set<InetAddress> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }.toSet()
    }.getOrDefault(emptySet())
}
