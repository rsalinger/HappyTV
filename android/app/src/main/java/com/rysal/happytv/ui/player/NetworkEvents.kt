package com.rysal.happytv.ui.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest

/**
 * #267: connectivity changes for the playback event log: the network came, went, or changed kind
 * (Wi-Fi, Ethernet, cellular) or validation. Only reported while [active] says a player exists,
 * and only as short words: no network names, no addresses.
 *
 * Uses `registerNetworkCallback` (API 21+; the app's minimum is 23) with the ACCESS_NETWORK_STATE
 * permission the app already holds. Every call is guarded: a device without the service logs nothing.
 */
internal class NetworkEvents(
    private val context: Context,
    private val emit: (String) -> Unit,
    private val active: () -> Boolean,
) {
    private var manager: ConnectivityManager? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var lastDescription: String? = null

    fun start() {
        if (callback != null) return
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = report("network available", cm.describe(network))

                override fun onLost(network: Network) {
                    lastDescription = null
                    if (active()) emit("network lost")
                }

                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
                    report("network changed", describe(capabilities))
            }
            cm.registerNetworkCallback(
                NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),
                cb,
            )
            manager = cm
            callback = cb
        } catch (e: Throwable) {
            // No connectivity service: nothing to log.
        }
    }

    fun stop() {
        val cb = callback ?: return
        callback = null
        try {
            manager?.unregisterNetworkCallback(cb)
        } catch (e: Throwable) {
            // Already gone.
        }
        manager = null
    }

    private fun report(what: String, description: String) {
        // The same description twice in a row is noise (capability callbacks repeat).
        if (description == lastDescription) return
        lastDescription = description
        if (active()) emit("$what $description")
    }

    private fun ConnectivityManager.describe(network: Network): String =
        getNetworkCapabilities(network)?.let { describe(it) } ?: "transport=unknown"

    private fun describe(caps: NetworkCapabilities): String {
        val transport = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "other"
        }
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        return "transport=$transport validated=$validated"
    }
}
