package com.imagedrop

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress

data class DiscoveredService(
    val name: String,
    val host: InetAddress,
    val port: Int
)

class ServiceDiscovery(private val context: Context) {

    companion object {
        private const val TAG = "ServiceDiscovery"
        private const val SERVICE_TYPE = "_imagedrop._tcp."
        private const val DISCOVERY_TIMEOUT_MS = 5000L
        private const val MAX_RETRIES = 3
    }

    private val nsdManager: NsdManager by lazy {
        context.getSystemService(Context.NSD_SERVICE) as NsdManager
    }
    private val wifiManager: WifiManager by lazy {
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    }
    private var multicastLock: WifiManager.MulticastLock? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val discoveredServices = mutableListOf<NsdServiceInfo>()
    private val resolvedServices = mutableListOf<DiscoveredService>()
    @Volatile
    private var serviceFoundEvent = CompletableDeferred<Unit>()
    @Volatile
    private var isDiscovering = false

    suspend fun discoverServices(): List<DiscoveredService> = withContext(Dispatchers.IO) {
        // Try multiple times - mDNS can be flaky
        for (attempt in 1..MAX_RETRIES) {
            Log.d(TAG, "Discovery attempt $attempt/$MAX_RETRIES")

            val results = doDiscovery()
            if (results.isNotEmpty()) {
                return@withContext results
            }

            if (attempt < MAX_RETRIES) {
                delay(500) // Brief pause between retries
            }
        }

        emptyList()
    }

    private fun acquireMulticastLock() {
        if (multicastLock == null) {
            multicastLock = wifiManager.createMulticastLock("imagedrop_discovery")
            multicastLock?.setReferenceCounted(false)
        }
        if (multicastLock?.isHeld == false) {
            multicastLock?.acquire()
            Log.d(TAG, "Multicast lock acquired")
        }
    }

    private fun releaseMulticastLock() {
        if (multicastLock?.isHeld == true) {
            multicastLock?.release()
            Log.d(TAG, "Multicast lock released")
        }
    }

    private suspend fun doDiscovery(): List<DiscoveredService> = withContext(Dispatchers.IO) {
        // Clean up any previous discovery
        stopDiscovery()
        delay(100) // Give NsdManager time to clean up

        // Acquire multicast lock to receive mDNS packets
        acquireMulticastLock()

        resolvedServices.clear()
        discoveredServices.clear()
        serviceFoundEvent = CompletableDeferred()

        discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                Log.d(TAG, "Discovery started for $serviceType")
                isDiscovering = true
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                Log.d(TAG, "Service found: ${serviceInfo.serviceName} type: ${serviceInfo.serviceType}")
                if (serviceInfo.serviceType.contains("imagedrop")) {
                    synchronized(discoveredServices) {
                        discoveredServices.add(serviceInfo)
                    }
                    // Signal that we found at least one service
                    if (!serviceFoundEvent.isCompleted) {
                        serviceFoundEvent.complete(Unit)
                    }
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                Log.d(TAG, "Service lost: ${serviceInfo.serviceName}")
                synchronized(discoveredServices) {
                    discoveredServices.removeAll { it.serviceName == serviceInfo.serviceName }
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.d(TAG, "Discovery stopped")
                isDiscovering = false
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(TAG, "Discovery start failed: $errorCode")
                isDiscovering = false
                if (!serviceFoundEvent.isCompleted) {
                    serviceFoundEvent.complete(Unit)
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(TAG, "Discovery stop failed: $errorCode")
                isDiscovering = false
            }
        }

        try {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)

            // Wait until we find a service OR timeout
            withTimeoutOrNull(DISCOVERY_TIMEOUT_MS) {
                serviceFoundEvent.await()
                // Give a bit more time to find additional services
                delay(500)
            }

            // Stop NSD discovery before resolving (but keep multicast lock)
            stopNsdDiscovery()

            // Resolve all discovered services
            val toResolve = synchronized(discoveredServices) { discoveredServices.toList() }
            for (serviceInfo in toResolve) {
                resolveService(serviceInfo)?.let { resolved ->
                    resolvedServices.add(resolved)
                }
            }

        } catch (e: Exception) {
            Log.e(TAG, "Discovery error", e)
            stopNsdDiscovery()
        } finally {
            releaseMulticastLock()
        }

        resolvedServices.toList()
    }

    private fun stopNsdDiscovery() {
        try {
            discoveryListener?.let { listener ->
                nsdManager.stopServiceDiscovery(listener)
            }
        } catch (e: IllegalArgumentException) {
            Log.d(TAG, "Discovery already stopped")
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping discovery", e)
        }
        discoveryListener = null
        isDiscovering = false
    }

    private suspend fun resolveService(serviceInfo: NsdServiceInfo): DiscoveredService? =
        withContext(Dispatchers.IO) {
            val result = CompletableDeferred<DiscoveredService?>()

            val resolveListener = object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.e(TAG, "Resolve failed for ${serviceInfo.serviceName}: $errorCode")
                    result.complete(null)
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    Log.d(TAG, "Resolved: ${serviceInfo.serviceName} at ${serviceInfo.host}:${serviceInfo.port}")
                    result.complete(
                        DiscoveredService(
                            name = serviceInfo.serviceName,
                            host = serviceInfo.host,
                            port = serviceInfo.port
                        )
                    )
                }
            }

            try {
                nsdManager?.resolveService(serviceInfo, resolveListener)
                withTimeoutOrNull(3000L) {
                    result.await()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error resolving service", e)
                null
            }
        }

    fun stopDiscovery() {
        try {
            discoveryListener?.let { listener ->
                nsdManager.stopServiceDiscovery(listener)
            }
        } catch (e: IllegalArgumentException) {
            // Listener was not registered or already unregistered - ignore
            Log.d(TAG, "Discovery already stopped")
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping discovery", e)
        }
        discoveryListener = null
        isDiscovering = false
        releaseMulticastLock()
    }
}
