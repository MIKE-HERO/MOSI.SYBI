package com.sybi.mosi.network

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.NetworkInterface

/** Estado de conectividad listo para mostrarse en UI o incluirse en telemetria. */
data class ConnectivityStatus(
    val wifiEnabled: Boolean,
    val wifiConnected: Boolean,
    val ethernetConnected: Boolean,
    val internetAvailable: Boolean,
    val ssid: String?,
    val transport: String,
    val signalDbm: Int? = null,
    val signalLevel: Int? = null,
    val downlinkKbps: Int = -1,
    val upstreamKbps: Int = -1,
    val interfaceName: String? = null,
    val localIp: String? = null,
    /**
     * MAC de la interfaz por la que sale el trafico, leida de
     * NetworkInterface.hardwareAddress. No se usa WifiInfo.getMacAddress():
     * desde Android 11 devuelve 02:00:00:00:00:00 para cualquier app sin
     * privilegios, asi que seria un dato inventado. La de ethernet -- que es
     * la que usan las cabinas -- si se puede leer por esta via.
     */
    val macAddress: String? = null
)

object ConnectivityStatusProvider {

    /**
     * Pasa los bytes crudos a aa:bb:cc:dd:ee:ff. Descarta la MAC anonima que
     * Android entrega cuando no hay permiso para la real: reportarla seria
     * peor que no reportar nada, porque todas las cabinas se veririan iguales.
     */
    internal fun formatearMac(bytes: ByteArray?): String? {
        if (bytes == null || bytes.size != 6) return null
        val mac = bytes.joinToString(":") { "%02x".format(it) }
        return mac.takeUnless { it == "02:00:00:00:00:00" || it == "00:00:00:00:00:00" }
    }

    @SuppressLint("MissingPermission")
    fun get(context: Context): ConnectivityStatus {
        val appContext = context.applicationContext
        val connectivityManager =
            appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

        var wifiConnected = false
        var ethernetConnected = false
        var internetAvailable = false
        var downlinkKbps = -1
        var upstreamKbps = -1

        connectivityManager.allNetworks.forEach { network ->
            val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return@forEach
            val isUsable = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)

            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                wifiConnected = true
            }
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                ethernetConnected = true
            }
            if (isUsable && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                internetAvailable = true
            }
            if (isUsable) {
                if (capabilities.linkDownstreamBandwidthKbps > 0) {
                    downlinkKbps = capabilities.linkDownstreamBandwidthKbps
                }
                if (capabilities.linkUpstreamBandwidthKbps > 0) {
                    upstreamKbps = capabilities.linkUpstreamBandwidthKbps
                }
            }
        }

        val rawSsid = runCatching { wifiManager.connectionInfo?.ssid }.getOrNull()
        val ssid = rawSsid
            ?.removeSurrounding("\"")
            ?.takeUnless { it.isBlank() || it.equals("<unknown ssid>", ignoreCase = true) }

        var signalDbm: Int? = null
        var signalLevel: Int? = null
        if (wifiConnected) {
            val info = runCatching { wifiManager.connectionInfo }.getOrNull()
            if (info != null && info.rssi != -127) {
                signalDbm = info.rssi
                signalLevel = runCatching { WifiManager.calculateSignalLevel(info.rssi, 5) }.getOrNull()
            }
        }

        var localIp: String? = null
        var interfaceName: String? = null
        var macAddress: String? = null
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val intf = interfaces.nextElement()
                if (intf.isLoopback || !intf.isUp) continue
                val addrs = intf.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        localIp = addr.hostAddress
                        interfaceName = intf.name
                        macAddress = formatearMac(runCatching { intf.hardwareAddress }.getOrNull())
                        break
                    }
                }
                if (localIp != null) break
            }
        } catch (_: Exception) {}

        val transport = when {
            ethernetConnected -> "ethernet"
            wifiConnected -> "wifi"
            else -> "none"
        }

        return ConnectivityStatus(
            wifiEnabled = wifiManager.isWifiEnabled,
            wifiConnected = wifiConnected,
            ethernetConnected = ethernetConnected,
            internetAvailable = internetAvailable,
            ssid = if (wifiConnected) ssid else null,
            transport = transport,
            signalDbm = signalDbm,
            signalLevel = signalLevel,
            downlinkKbps = downlinkKbps,
            upstreamKbps = upstreamKbps,
            interfaceName = interfaceName,
            localIp = localIp,
            macAddress = macAddress
        )
    }
}
