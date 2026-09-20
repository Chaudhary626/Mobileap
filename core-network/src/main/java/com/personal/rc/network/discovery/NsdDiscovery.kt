package com.personal.rc.network.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import java.net.InetAddress

data class DiscoveredAgent(
    val serviceName: String,
    val host: InetAddress,
    val port: Int
)

/**
 * Discovers local Agent instances advertised via mDNS / NSD.
 */
class NsdDiscovery(private val context: Context) {

    companion object {
        private const val TAG = "NsdDiscovery"
    }

    private val nsdManager: NsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    fun startDiscovery(onAgentDiscovered: (DiscoveredAgent) -> Unit) {
        stopDiscovery()

        discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Log.i(TAG, "Service discovery started: $regType")
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                Log.i(TAG, "Service discovery found: ${service.serviceName}")
                if (service.serviceType.contains("rc-agent")) {
                    resolveService(service, onAgentDiscovered)
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                Log.w(TAG, "Service lost: ${service.serviceName}")
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.i(TAG, "Discovery stopped: $serviceType")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(TAG, "Discovery start failed: error code $errorCode")
                stopDiscovery()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(TAG, "Discovery stop failed: error code $errorCode")
            }
        }

        try {
            nsdManager.discoverServices(
                NsdAdvertiser.SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                discoveryListener
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start discovering services", e)
        }
    }

    private fun resolveService(serviceInfo: NsdServiceInfo, callback: (DiscoveredAgent) -> Unit) {
        val resolveListener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(service: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "Resolve failed for ${service.serviceName}: error $errorCode")
            }

            override fun onServiceResolved(resolved: NsdServiceInfo) {
                Log.i(TAG, "Resolved agent service: ${resolved.host}:${resolved.port}")
                resolved.host?.let { host ->
                    callback(
                        DiscoveredAgent(
                            serviceName = resolved.serviceName,
                            host = host,
                            port = resolved.port
                        )
                    )
                }
            }
        }

        try {
            nsdManager.resolveService(serviceInfo, resolveListener)
        } catch (e: Exception) {
            Log.e(TAG, "Error resolving service", e)
        }
    }

    fun stopDiscovery() {
        discoveryListener?.let {
            try {
                nsdManager.stopServiceDiscovery(it)
            } catch (e: Exception) {
                Log.e(TAG, "Error stopping NSD discovery", e)
            }
            discoveryListener = null
        }
    }
}
