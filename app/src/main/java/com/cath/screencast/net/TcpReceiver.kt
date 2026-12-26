package com.cath.screencast.net

import com.cath.screencast.log.AppLogger as SessionLog
import com.cath.screencast.model.StreamStats
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import kotlin.concurrent.thread

class TcpReceiver : IReceiver {
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var isListening = false
    private var listenerThread: Thread? = null
    
    @Volatile
    private var currentClientSocket: Socket? = null
    @Volatile
    private var currentClientThread: Thread? = null

    // Callback for decoded frames: (frameBytes, size, isKeyframe, isCodecConfig, isHevc, timestampMs, seq)
    override var onFrameAssembled: ((ByteArray, Int, Boolean, Boolean, Boolean, Long, Int) -> Unit)? = null
    // Callback for completed audio frames: (aacBytes, size, isCodecConfig, timestampMs)
    override var onAudioFrame: ((ByteArray, Int, Boolean, Long) -> Unit)? = null
    override var onStatsUpdated: ((StreamStats) -> Unit)? = null
    override var onReferenceLost: (() -> Unit)? = null
    override var onStreamStop: (() -> Unit)? = null

    @Volatile
    override var jitterBufferMs: Int = 0

    // Per-window stats
    private var windowReceivedFrames = 0L
    private var windowBytesReceived = 0L
    private var lastStatsResetTime = System.currentTimeMillis()
    private var currentFps = 0f
    private var currentBitrateMbps = 0f

    @Volatile
    private var lastReportedNetworkLossPercent: Float = 0f
    @Volatile
    private var lastReportedRttMs: Int = 0

    fun setRttStats(rttMs: Int, lossPercent: Float) {
        lastReportedRttMs = rttMs
        lastReportedNetworkLossPercent = lossPercent
    }

    private var totalReceivedFrames = 0L
    private var totalBytesReceived = 0L

    private var udpProbeSocket: java.net.DatagramSocket? = null
    private var udpProbeThread: Thread? = null

    override fun start(port: Int) {
        stop()
        isListening = true

        udpProbeThread = thread(start = true, name = "TcpReceiverUdpProbeThread") {
            try {
                val ds = java.net.DatagramSocket(null)
                ds.reuseAddress = true
                ds.bind(InetSocketAddress(port))
                udpProbeSocket = ds
                val buffer = ByteArray(2000)
                val dp = java.net.DatagramPacket(buffer, buffer.size)
                while (isListening && !ds.isClosed) {
                    dp.length = buffer.size
                    ds.receive(dp)
                    val length = dp.length
                    if (length >= PacketProtocol.HEADER_SIZE) {
                        val probe = PacketProtocol.readProbeSequence(buffer, length)
                        if (probe != null && !probe.isReply && !probe.isIdrRequest) {
                            val reply = PacketProtocol.buildPingReplyPacket(probe.seq, probe.echoedNanos)
                            ds.send(java.net.DatagramPacket(reply, reply.size, dp.address, dp.port))
                        }
                    }
                }
            } catch (e: Exception) {
                // Ignore
            }
        }

        listenerThread = thread(start = true, name = "TcpReceiverListenerThread") {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(port))
                serverSocket = ss
                SessionLog.i(TAG, "TCP Stream Receiver listening on port $port...")

                while (isListening && !ss.isClosed) {
                    try {
                        val clientSocket = ss.accept()
                        
                        // Close previous connection to drop old deadlocked senders and wait briefly for old thread to exit
                        val oldClientThread = currentClientThread
                        try { currentClientSocket?.close() } catch (_: Exception) {}
                        oldClientThread?.interrupt()
                        if (oldClientThread != null && oldClientThread.isAlive) {
                            try { oldClientThread.join(500L) } catch (_: Exception) {}
                        }
                        currentClientSocket = clientSocket
                        
                        clientSocket.tcpNoDelay = true
                        clientSocket.receiveBufferSize = 4 * 1024 * 1024
                        val clientIp = clientSocket.inetAddress.hostAddress
                        SessionLog.i(TAG, "TCP Receiver accepted stream connection from $clientIp")

                        currentClientThread = kotlin.concurrent.thread(start = true, name = "TcpReceiverClientThread") {
                            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY)
                            try {
                                val dis = DataInputStream(BufferedInputStream(clientSocket.getInputStream(), 512 * 1024))
                                val headerBuf = ByteArray(20)
                                var reusablePayloadBuf = ByteArray(512 * 1024)

                                while (isListening && !clientSocket.isClosed && currentClientSocket == clientSocket) {
                                    if (totalReceivedFrames <= 5L) {
                                        SessionLog.d(TAG, "TCP waiting to read 20-byte header...")
                                    }
                                    dis.readFully(headerBuf, 0, 20)

                                    if (headerBuf[0] != PacketProtocol.MAGIC_0 || headerBuf[1] != PacketProtocol.MAGIC_1) {
                                        SessionLog.w(TAG, "Header magic mismatch in TCP stream! Closing client socket.")
                                        break
                                    }

                                    val flags = headerBuf[3].toInt() and 0xFF
                                    val isKeyframe = (flags and PacketProtocol.FLAG_KEYFRAME.toInt()) != 0
                                    val isCodecConfig = (flags and PacketProtocol.FLAG_CODEC_CONFIG.toInt()) != 0
                                    val isHevc = (flags and PacketProtocol.FLAG_CODEC_HEVC.toInt()) != 0
                                    val isAudio = (flags and PacketProtocol.FLAG_AUDIO.toInt()) != 0
                                    val isPingStats = (flags and PacketProtocol.FLAG_PING_STATS.toInt()) != 0
                                    val isStreamStop = (flags == (PacketProtocol.FLAG_STREAM_STOP.toInt() and 0xFF))

                                    val bb = ByteBuffer.wrap(headerBuf, 4, 16)
                                    val frameSeq = bb.int
                                    val timestampMs = bb.long
                                    val payloadSize = bb.int
                                    
                                    if (isStreamStop) {
                                        SessionLog.i(TAG, "Received STREAM_STOP packet via TCP")
                                        onStreamStop?.invoke()
                                        continue
                                    }
                                    
                                    if (totalReceivedFrames <= 5L) {
                                        SessionLog.i(TAG, "TCP recv header: seq=$frameSeq size=$payloadSize isAudio=$isAudio isBeacon=$isPingStats")
                                    }

                                    if (isPingStats) {
                                        if (payloadSize != 8) {
                                            SessionLog.w(TAG, "Invalid FLAG_PING_STATS payload size: $payloadSize")
                                            break
                                        }
                                        val rttMs = dis.readInt()
                                        val lossBp = dis.readInt()
                                        setRttStats(rttMs, lossBp / 100f)
                                        tickStats()
                                        continue
                                    }

                                    if (payloadSize < 0 || payloadSize > 10_000_000) {
                                        SessionLog.w(TAG, "Invalid payload size $payloadSize in TCP stream!")
                                        break
                                    }

                                    if (reusablePayloadBuf.size < payloadSize) {
                                        reusablePayloadBuf = ByteArray(Math.max(payloadSize, reusablePayloadBuf.size * 2))
                                    }
                                    dis.readFully(reusablePayloadBuf, 0, payloadSize)

                                    totalBytesReceived += 20 + payloadSize
                                    windowBytesReceived += 20 + payloadSize

                                    if (isAudio) {
                                        onAudioFrame?.invoke(reusablePayloadBuf, payloadSize, isCodecConfig, timestampMs)
                                    } else {
                                        if (!isCodecConfig) {
                                            totalReceivedFrames++
                                            windowReceivedFrames++
                                        }
                                        onFrameAssembled?.invoke(reusablePayloadBuf, payloadSize, isKeyframe, isCodecConfig, isHevc, timestampMs, frameSeq)
                                    }

                                    tickStats()
                                }
                            } catch (e: Exception) {
                                if (isListening && currentClientSocket == clientSocket) {
                                    SessionLog.w(TAG, "TCP Receiver stream connection disconnected: ${e.message}")
                                    onStreamStop?.invoke()
                                }
                            } finally {
                                try { clientSocket.close() } catch (_: Exception) {}
                                if (currentClientSocket == clientSocket) currentClientSocket = null
                            }
                        }
                    } catch (e: Exception) {
                        if (isListening) {
                            SessionLog.w(TAG, "TCP Receiver accept failed: ${e.message}")
                        }
                    }
                }
            } catch (e: Exception) {
                if (isListening) {
                    SessionLog.e(TAG, "TCP Receiver listener thread exception", e)
                }
            }
        }
    }

    private fun tickStats() {
        val now = System.currentTimeMillis()
        val elapsed = now - lastStatsResetTime
        if (elapsed >= 1000L) {
            currentFps = (windowReceivedFrames * 1000f) / elapsed
            currentBitrateMbps = (windowBytesReceived * 8f) / (elapsed * 1000f)

            val stats = StreamStats(
                isReceiving = true,
                fps = currentFps,
                bitrateMbps = currentBitrateMbps,
                latencyMs = 0L,
                totalFrames = totalReceivedFrames,
                droppedFrames = 0L,
                packetLossPercent = 0f,
                lossTimeoutPercent = 0f,
                lossEvictedPercent = 0f,
                lossNetworkPercent = lastReportedNetworkLossPercent,
                rttMs = lastReportedRttMs,
                inFlightBytes = 0L,
                statsTimestampMs = now
            )

            onStatsUpdated?.invoke(stats)

            windowReceivedFrames = 0
            windowBytesReceived = 0
            lastStatsResetTime = now
        }
    }

    override fun stop() {
        isListening = false
        val listenerRef = listenerThread
        val probeRef = udpProbeThread
        val clientRef = currentClientThread
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        try { udpProbeSocket?.close() } catch (_: Exception) {}
        udpProbeSocket = null
        try { currentClientSocket?.close() } catch (_: Exception) {}
        currentClientSocket = null

        listenerRef?.interrupt()
        probeRef?.interrupt()
        clientRef?.interrupt()
        try { listenerRef?.join(500L) } catch (_: Exception) {}
        try { probeRef?.join(500L) } catch (_: Exception) {}
        try { clientRef?.join(500L) } catch (_: Exception) {}
        listenerThread = null
        udpProbeThread = null
        currentClientThread = null

        totalReceivedFrames = 0
        totalBytesReceived = 0
        windowReceivedFrames = 0
        windowBytesReceived = 0
    }

    companion object {
        private const val TAG = "TcpReceiver"
    }
}
