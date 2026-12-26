package com.cath.screencast.net

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import com.cath.screencast.log.AppLogger
import com.cath.screencast.model.DiscoveredDevice
import com.cath.screencast.model.TransportProtocol
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

class LanDiscovery(private val context: Context? = null) {
    @Volatile
    private var isScanning = false
    @Volatile
    private var isAnnouncing = false

    @Volatile
    private var scanSocket: DatagramSocket? = null
    @Volatile
    private var announceSocket: DatagramSocket? = null

    private var scanThread: Thread? = null
    private var announceThread: Thread? = null

    private var multicastLock: WifiManager.MulticastLock? = null

    val discoveredDevices = ConcurrentHashMap<String, DiscoveredDevice>()
    var onDevicesUpdated: ((List<DiscoveredDevice>) -> Unit)? = null
    var deviceNameProvider: (() -> String)? = null

    @Synchronized
    private fun acquireMulticastLock() {
        try {
            if (multicastLock == null && context != null) {
                val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                multicastLock = wifiManager?.createMulticastLock("QuestCastLanDiscovery")?.apply {
                    setReferenceCounted(true)
                    acquire()
                }
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed to acquire MulticastLock", e)
        }
    }

    @Synchronized
    private fun releaseMulticastLock() {
        try {
            if (!isScanning && !isAnnouncing) {
                multicastLock?.let {
                    if (it.isHeld) it.release()
                }
                multicastLock = null
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed to release MulticastLock", e)
        }
    }

    private var cachedBroadcastAddrs: List<InetAddress> = emptyList()
    private var lastBroadcastAddrRefresh = 0L

    private fun getBroadcastAddresses(): List<InetAddress> {
        val now = System.currentTimeMillis()
        if (cachedBroadcastAddrs.isNotEmpty() && now - lastBroadcastAddrRefresh < 30_000L) {
            return cachedBroadcastAddrs
        }
        val list = mutableListOf<InetAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (iface.isLoopback || !iface.isUp) continue
                for (ia in iface.interfaceAddresses) {
                    val bcast = ia.broadcast
                    if (bcast != null) {
                        list.add(bcast)
                    }
                }
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Error enumerating broadcast addresses", e)
        }
        try {
            list.add(InetAddress.getByName("255.255.255.255"))
        } catch (e: Exception) {}
        val distinct = list.distinct()
        cachedBroadcastAddrs = distinct
        lastBroadcastAddrRefresh = now
        return distinct
    }

    fun startScanning() {
        if (isScanning) return
        isScanning = true
        acquireMulticastLock()
        discoveredDevices.clear()

        scanThread = thread(start = true, name = "LanDiscoveryScanner") {
            var ds: DatagramSocket? = null
            try {
                ds = DatagramSocket()
                ds.broadcast = true
                scanSocket = ds

                var lastPingTime = 0L
                val buffer = ByteArray(1024)
                val packet = DatagramPacket(buffer, buffer.size)

                while (isScanning && !ds.isClosed) {
                    val now = System.currentTimeMillis()
                    if (now - lastPingTime >= 2000) {
                        lastPingTime = now
                        sendPingBroadcast(ds)
                    }

                    ds.soTimeout = 1000
                    try {
                        packet.length = buffer.size
                        ds.receive(packet)
                        val message = String(packet.data, 0, packet.length).trim()
                        val senderIp = packet.address.hostAddress ?: continue

                        val parsed = parseDiscoveryMessage(message)
                        if (parsed != null) {
                            val (devName, port, protocol) = parsed
                            val rtt = if (lastPingTime > 0) {
                                (System.currentTimeMillis() - lastPingTime).coerceIn(1, 999).toInt()
                            } else {
                                5
                            }
                            val device = DiscoveredDevice(
                                deviceName = devName,
                                ipAddress = senderIp,
                                port = port,
                                protocol = protocol,
                                lastSeenMs = System.currentTimeMillis(),
                                pingMs = rtt
                            )
                            discoveredDevices[senderIp] = device
                            evictStaleDevices(System.currentTimeMillis())
                            onDevicesUpdated?.invoke(discoveredDevices.values.toList())
                        }
                    } catch (e: Exception) {
                        // Socket timeout or receive error
                        if (evictStaleDevices(System.currentTimeMillis())) {
                            onDevicesUpdated?.invoke(discoveredDevices.values.toList())
                        }
                    }
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "Scanner error", e)
            } finally {
                try {
                    ds?.close()
                } catch (e: Exception) {}
                scanSocket = null
                releaseMulticastLock()
            }
        }
    }

    private fun sendPingBroadcast(socket: DatagramSocket) {
        try {
            val pingMsg = PacketProtocol.DISCOVERY_PING.toByteArray()
            val bcastAddrs = getBroadcastAddresses()
            for (addr in bcastAddrs) {
                try {
                    val packet = DatagramPacket(
                        pingMsg,
                        pingMsg.size,
                        addr,
                        PacketProtocol.DISCOVERY_PORT
                    )
                    socket.send(packet)
                } catch (e: Exception) {}
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Broadcast ping failed", e)
        }
    }

    fun startAnnouncing(listenPort: Int, protocol: TransportProtocol = TransportProtocol.UDP) {
        stopAnnouncing()
        isAnnouncing = true
        acquireMulticastLock()

        announceThread = thread(start = true, name = "LanDiscoveryAnnouncer") {
            var ds: DatagramSocket? = null
            try {
                ds = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(java.net.InetSocketAddress(PacketProtocol.DISCOVERY_PORT))
                    broadcast = true
                }
                announceSocket = ds

                fun resolveDeviceName(): String {
                    val manufacturerName = Build.MANUFACTURER.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
                    val fallbackName = "$manufacturerName ${Build.MODEL}"
                    val customName = deviceNameProvider?.invoke()
                    return if (!customName.isNullOrBlank()) customName else fallbackName
                }

                fun sendBeaconBroadcast() {
                    try {
                        val deviceName = resolveDeviceName()
                        val beaconMsg = "${PacketProtocol.DISCOVERY_BEACON_PREFIX}$deviceName:$listenPort:${protocol.name}"
                        val beaconBytes = beaconMsg.toByteArray()
                        val bcastAddrs = getBroadcastAddresses()
                        for (addr in bcastAddrs) {
                            try {
                                val beaconPacket = DatagramPacket(
                                    beaconBytes,
                                    beaconBytes.size,
                                    addr,
                                    PacketProtocol.DISCOVERY_PORT
                                )
                                ds.send(beaconPacket)
                            } catch (e: Exception) {}
                        }
                        AppLogger.d(TAG, "Discovery beacon broadcast sent (${protocol.name}, port $listenPort): $beaconMsg")
                    } catch (e: Exception) {
                        AppLogger.w(TAG, "Beacon broadcast failed", e)
                    }
                }

                // Send initial beacon broadcast
                sendBeaconBroadcast()

                var lastBeaconTime = System.currentTimeMillis()
                val buffer = ByteArray(1024)
                val packet = DatagramPacket(buffer, buffer.size)

                AppLogger.d(TAG, "LanDiscovery Announcer listening on port ${PacketProtocol.DISCOVERY_PORT}, protocol=${protocol.name}")

                while (isAnnouncing && !ds.isClosed) {
                    val now = System.currentTimeMillis()
                    if (now - lastBeaconTime >= 2000) {
                        lastBeaconTime = now
                        sendBeaconBroadcast()
                    }

                    try {
                        packet.length = buffer.size
                        ds.soTimeout = 1000
                        ds.receive(packet)
                        val message = String(packet.data, 0, packet.length).trim()

                        if (message == PacketProtocol.DISCOVERY_PING) {
                            val deviceName = resolveDeviceName()
                            val replyMsg = "${PacketProtocol.DISCOVERY_ACK_PREFIX}$deviceName:$listenPort:${protocol.name}"
                            val replyBytes = replyMsg.toByteArray()
                            val replyPacket = DatagramPacket(
                                replyBytes,
                                replyBytes.size,
                                packet.address,
                                packet.port
                            )
                            ds.send(replyPacket)
                            AppLogger.d(TAG, "Replied to DISCOVERY_PING from ${packet.address.hostAddress}:${packet.port} with $replyMsg")
                        }
                    } catch (e: Exception) {
                        // Timeout or non-fatal receive exception
                    }
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "Announcer error", e)
            } finally {
                try {
                    ds?.close()
                } catch (e: Exception) {}
                announceSocket = null
                releaseMulticastLock()
            }
        }
    }

    fun stopScanning() {
        isScanning = false
        try {
            scanSocket?.close()
        } catch (e: Exception) {
            // Ignore
        }
        scanSocket = null
        val threadRef = scanThread
        scanThread = null
        threadRef?.interrupt()
        if (threadRef != null && android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            try {
                threadRef.join(500)
            } catch (e: Exception) {}
        }
        releaseMulticastLock()
    }

    fun stopAnnouncing() {
        isAnnouncing = false
        try {
            announceSocket?.close()
        } catch (e: Exception) {
            // Ignore
        }
        announceSocket = null
        val threadRef = announceThread
        announceThread = null
        threadRef?.interrupt()
        if (threadRef != null && android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            try {
                threadRef.join(500)
            } catch (e: Exception) {}
        }
        releaseMulticastLock()
    }

    private fun evictStaleDevices(now: Long): Boolean {
        var removed = false
        val iter = discoveredDevices.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (now - entry.value.lastSeenMs > DEVICE_STALE_TIMEOUT_MS) {
                iter.remove()
                removed = true
            }
        }
        return removed
    }

    companion object {
        private const val TAG = "LanDiscovery"
        private const val DEVICE_STALE_TIMEOUT_MS = 10_000L

        /**
         * Parses `<prefix><deviceName>:<port>:<protocol>` from the right so device names
         * containing colons (e.g. "Alice: Quest 3") do not break port/protocol extraction.
         */
        internal fun parseDiscoveryMessage(message: String): Triple<String, Int, TransportProtocol>? {
            val payload = when {
                message.startsWith(PacketProtocol.DISCOVERY_ACK_PREFIX) ->
                    message.removePrefix(PacketProtocol.DISCOVERY_ACK_PREFIX)
                message.startsWith(PacketProtocol.DISCOVERY_BEACON_PREFIX) ->
                    message.removePrefix(PacketProtocol.DISCOVERY_BEACON_PREFIX)
                else -> return null
            }
            val lastColon = payload.lastIndexOf(':')
            if (lastColon <= 0) {
                return Triple(payload.ifBlank { "Android Receiver" }, 8888, TransportProtocol.UDP)
            }
            val tail = payload.substring(lastColon + 1).uppercase()
            val maybeProto = try { TransportProtocol.valueOf(tail) } catch (_: Exception) { null }
            return if (maybeProto != null) {
                val beforeProto = payload.substring(0, lastColon)
                val portColon = beforeProto.lastIndexOf(':')
                if (portColon > 0) {
                    val port = beforeProto.substring(portColon + 1).toIntOrNull()
                    if (port != null && port in 1..65535) {
                        val name = beforeProto.substring(0, portColon).ifBlank { "Android Receiver" }
                        Triple(name, port, maybeProto)
                    } else {
                        Triple(beforeProto.ifBlank { "Android Receiver" }, 8888, maybeProto)
                    }
                } else {
                    Triple(beforeProto.ifBlank { "Android Receiver" }, 8888, maybeProto)
                }
            } else {
                val port = payload.substring(lastColon + 1).toIntOrNull()
                if (port != null && port in 1..65535) {
                    val name = payload.substring(0, lastColon).ifBlank { "Android Receiver" }
                    Triple(name, port, TransportProtocol.UDP)
                } else {
                    Triple(payload.ifBlank { "Android Receiver" }, 8888, TransportProtocol.UDP)
                }
            }
        }
    }
}
