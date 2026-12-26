package com.cath.screencast.net

import com.cath.screencast.log.AppLogger as SessionLog
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Sender-side RTT probe over UDP ping.
 */
class RttProbe {
    @Volatile
    private var socket: DatagramSocket? = null
    private var targetAddress: InetAddress? = null
    private var targetPort: Int = 0

    private val seqCounter = AtomicInteger(0)
    /** Outstanding probes: probeSeq -> System.nanoTime() at send. */
    private val inFlight = ConcurrentHashMap<Int, Long>()

    private var scheduler: ScheduledExecutorService? = null
    private var listenerThread: Thread? = null
    @Volatile
    private var isRunning = false

    /** Sliding window of the most recent RTTs (nanos). */
    private val rttWindowNanos = ArrayDeque<Long>()
    private val rttWindowLock = Object()

    private val totalSent = AtomicLong(0L)
    private val totalLost = AtomicLong(0L)
    private val lifecycleLock = Any()

    /** Stats callback fired whenever the window rolls (≈ every second). */
    var onStats: ((ProbeStats) -> Unit)? = null
    var onIdrRequest: (() -> Unit)? = null

    data class ProbeStats(
        val lastRttMs: Int,           // newest sample; 0 if no reply yet
        val avgRttMs: Int,            // mean of window (excluding the cold-start sample)
        val p95RttMs: Int,            // 95th percentile over window (excluding cold-start)
        val jitterMs: Int,            // sample stdev in ms
        val sentCount: Long,          // cumulative probes sent since start()
        val lostCount: Long,          // cumulative probes that never came back
        val lossPercent: Float,       // (lost / sent) * 100; network-level loss estimate
        val windowSize: Int           // current number of samples in the window
    )

    fun start(targetIp: String, port: Int, socket: DatagramSocket? = null) {
        stop()
        try {
            this.targetPort = port
            // Reset window
            synchronized(rttWindowLock) { rttWindowNanos.clear() }
            inFlight.clear()
            totalSent.set(0L)
            totalLost.set(0L)

            val exec = Executors.newSingleThreadScheduledExecutor { r ->
                Thread({
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    r.run()
                }, "RttProbeSenderThread").also { it.isDaemon = true }
            }
            synchronized(lifecycleLock) {
                isRunning = true
                scheduler = exec
            }

            // Initialize socket and resolve targetAddress on background thread to avoid NetworkOnMainThreadException
            exec.execute {
                var createdSocket: DatagramSocket? = null
                try {
                    if (!isRunning) return@execute
                    val target = InetAddress.getByName(targetIp)
                    if (!isRunning) return@execute

                    val ds = socket ?: DatagramSocket().also {
                        it.soTimeout = 200
                        createdSocket = it
                    }

                    val replyThread: Thread
                    synchronized(lifecycleLock) {
                        if (!isRunning || scheduler !== exec) {
                            createdSocket?.close()
                            return@execute
                        }
                        this.targetAddress = target
                        this.socket = ds
                        replyThread = thread(start = true, name = "RttProbeReplyThread") {
                            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                            val buf = ByteArray(64)
                            val pkt = DatagramPacket(buf, buf.size)
                            while (isRunning) {
                                try {
                                    pkt.length = buf.size
                                    ds.receive(pkt)
                                    val probe = PacketProtocol.readProbeSequence(pkt.data, pkt.length) ?: continue
                                    if (probe.isIdrRequest) {
                                        SessionLog.i(TAG, "Received instant IDR Keyframe Request (PLI) via RTT probe channel! Forcing keyframe...")
                                        onIdrRequest?.invoke()
                                    } else if (probe.isReply) {
                                        handleReply(probe.seq, probe.echoedNanos)
                                    }
                                } catch (_: java.net.SocketTimeoutException) {
                                    sweepTimeouts()
                                } catch (e: Exception) {
                                    if (isRunning) {
                                        SessionLog.w(TAG, "RTT probe listener error: ${e.message}")
                                    }
                                }
                            }
                        }
                        this.listenerThread = replyThread

                        exec.scheduleAtFixedRate({
                            sendOneProbe()
                        }, 0L, pingIntervalMs, TimeUnit.MILLISECONDS)

                        exec.scheduleAtFixedRate({ publishStats() }, 1L, 1L, TimeUnit.SECONDS)
                    }

                    SessionLog.i(TAG, "RttProbe started → $targetIp:$port pingInterval=${pingIntervalMs}ms")
                } catch (_: RejectedExecutionException) {
                    createdSocket?.close()
                } catch (e: Exception) {
                    createdSocket?.close()
                    SessionLog.e(TAG, "RttProbe background init failed", e)
                    stop()
                }
            }
        } catch (e: Exception) {
            SessionLog.e(TAG, "RttProbe start failed", e)
            stop()
        }
    }

    private fun sendOneProbe() {
        val sock = socket ?: return
        val addr = targetAddress ?: return
        if (!isRunning) return
        try {
            val seq = seqCounter.incrementAndGet()
            val now = System.nanoTime()
            val bytes = PacketProtocol.buildPingPacket(seq, now)
            inFlight[seq] = now
            totalSent.incrementAndGet()
            sock.send(DatagramPacket(bytes, bytes.size, addr, targetPort))
        } catch (e: Exception) {
            SessionLog.w(TAG, "send probe failed: ${e.message}")
        }
    }

    private fun handleReply(seq: Int, echoedNanos: Long) {
        val sentNanos = inFlight.remove(seq) ?: return // not ours / already swept
        val rttNanos = System.nanoTime() - sentNanos
        if (rttNanos < 0) return // wrap-around safety
        synchronized(rttWindowLock) {
            rttWindowNanos.addLast(rttNanos)
            while (rttWindowNanos.size > WINDOW_SIZE) {
                rttWindowNanos.removeFirst()
            }
        }
    }

    private fun sweepTimeouts() {
        val nowNanos = System.nanoTime()
        val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(PROBE_TIMEOUT_MS)
        var lost = 0L
        for ((seq, sentNanos) in inFlight) {
            if (nowNanos - sentNanos > timeoutNanos) {
                if (inFlight.remove(seq) != null) {
                    lost++
                }
            }
        }
        if (lost > 0) {
            totalLost.addAndGet(lost)
        }
    }

    private fun publishStats() {
        sweepTimeouts()
        val sent = totalSent.get()
        val lost = totalLost.get()
        val snapshot = synchronized(rttWindowLock) { rttWindowNanos.toLongArray() }
        if (snapshot.isEmpty()) {
            onStats?.invoke(
                ProbeStats(
                    lastRttMs = 0,
                    avgRttMs = 0,
                    p95RttMs = 0,
                    jitterMs = 0,
                    sentCount = sent,
                    lostCount = lost,
                    lossPercent = if (sent > 0) (lost * 100f / sent) else 0f,
                    windowSize = 0
                )
            )
            return
        }
        val chronologicalMs = snapshot.map { TimeUnit.NANOSECONDS.toMillis(it).toInt() }
        val lastRtt = chronologicalMs.last()
        // Drop the oldest sample chronologically to ignore cold-start jitter (when window has >1 sample)
        val trimmed = if (chronologicalMs.size > 1) chronologicalMs.drop(1) else chronologicalMs
        val sorted = trimmed.sorted()
        val avg = sorted.average().toInt()
        val p95Idx = (sorted.size * 0.95f).toInt().coerceAtMost(sorted.size - 1)
        val p95 = sorted[p95Idx]
        val mean = sorted.average()
        val variance = sorted.sumOf { (it - mean).let { d -> d * d } } / sorted.size
        val jitter = Math.sqrt(variance).toInt()
        onStats?.invoke(
            ProbeStats(
                lastRttMs = lastRtt,
                avgRttMs = avg,
                p95RttMs = p95,
                jitterMs = jitter,
                sentCount = sent,
                lostCount = lost,
                lossPercent = if (sent > 0) (lost * 100f / sent) else 0f,
                windowSize = sorted.size
            )
        )
    }

    fun stop() {
        val schedRef: ScheduledExecutorService?
        val sockRef: DatagramSocket?
        val threadRef: Thread?
        synchronized(lifecycleLock) {
            isRunning = false
            schedRef = scheduler
            scheduler = null
            sockRef = socket
            socket = null
            threadRef = listenerThread
            listenerThread = null
            targetAddress = null
        }
        try {
            schedRef?.shutdownNow()
        } catch (_: Exception) {}
        threadRef?.interrupt()
        try {
            sockRef?.close()
        } catch (_: Exception) {}
        if (threadRef != null && threadRef !== Thread.currentThread()) {
            try {
                threadRef.join(500L)
            } catch (_: Exception) {}
        }
        inFlight.clear()
        synchronized(rttWindowLock) { rttWindowNanos.clear() }
    }

    companion object {
        private const val TAG = "RttProbe"
        private const val pingIntervalMs = 250L
        private const val PROBE_TIMEOUT_MS = 1500L
        private const val WINDOW_SIZE = 30
    }
}
