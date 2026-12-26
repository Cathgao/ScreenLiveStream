package com.cath.screencast.encoder

import android.content.ContentValues
import android.content.Context
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.media.MediaFormat
import android.media.MediaCodec
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.cath.screencast.log.AppLogger
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread

class MuxerManager(
    private val context: Context?,
    private val codecName: String,
    private val expectAudio: Boolean = true
) {
    private var mediaMuxer: MediaMuxer? = null
    private var muxerOutputFile: File? = null
    private var muxerUri: Uri? = null

    @Volatile
    var isStarted = false
        private set

    private var videoFormat: MediaFormat? = null
    private var audioFormat: MediaFormat? = null

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1

    // Per-track start PTS. Each track independently remembers the
    // PTS of its first sample; the muxer subtracts this from every
    // sample's PTS to produce a zero-based muxerPts. a/v sync is now
    // established at the sender, so the muxer just records whatever
    // the encoders hand in.
    // Unified baseline PTS. The first sample (video or audio) sets
    // baseStartPtsUs; all subsequent samples subtract this base to preserve
    // A/V sync and VFR frame timing.
    private var baseStartPtsUs = -1L
    private var prevVideoPtsUs = -1L
    private var prevAudioPtsUs = -1L

    var videoFramesWritten = 0
        private set

    var audioFramesWritten = 0
        private set

    private val lock = Any()
    private val startTimeMs = System.currentTimeMillis()

    private class SampleTask {
        var data: ByteArray = ByteArray(0)
        var size: Int = 0
        var ptsUs: Long = 0L
        var flags: Int = 0
        var isVideo: Boolean = true
    }

    private val writeQueue = ArrayBlockingQueue<SampleTask>(256)
    private val taskPool = ConcurrentLinkedQueue<SampleTask>()
    @Volatile
    private var isWriterRunning = false
    private var writerThread: Thread? = null
    @Volatile
    private var lastQueueDropLogMs = 0L

    private fun obtainSampleTask(minSize: Int): SampleTask {
        val task = taskPool.poll() ?: SampleTask()
        if (task.data.size < minSize) {
            task.data = ByteArray(Math.max(minSize, 64 * 1024))
        }
        return task
    }

    private fun recycleSampleTask(task: SampleTask) {
        taskPool.offer(task)
    }

    init {
        initMuxer()
        if (mediaMuxer != null) {
            startWriterThread()
        }
    }

    private fun startWriterThread() {
        isWriterRunning = true
        writerThread = thread(start = true, name = "MuxerWriterThread") {
            val bufferInfo = MediaCodec.BufferInfo()
            while (isWriterRunning || writeQueue.isNotEmpty()) {
                val task = try {
                    if (isWriterRunning) {
                        writeQueue.poll(100L, java.util.concurrent.TimeUnit.MILLISECONDS)
                    } else {
                        writeQueue.poll()
                    }
                } catch (_: InterruptedException) {
                    if (!isWriterRunning) writeQueue.poll() else null
                } ?: continue

                try {
                    val buf = ByteBuffer.wrap(task.data, 0, task.size)
                    bufferInfo.set(0, task.size, task.ptsUs, task.flags)
                    if (task.isVideo) {
                        writeVideoSample(buf, bufferInfo)
                    } else {
                        writeAudioSample(buf, bufferInfo)
                    }
                } finally {
                    recycleSampleTask(task)
                }
            }
        }
    }

    private fun initMuxer() {
        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "screen_record_${codecName}_$timeStamp.mp4"
        muxerUri = null
        muxerOutputFile = null

        // 1. MediaStore API for Android 10+ (API 29+) to write directly to public Movies/QuestCast
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && context != null) {
            try {
                val resolver = context.contentResolver
                val contentValues = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/QuestCast")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, contentValues)
                if (uri != null) {
                    try {
                        val pfd = resolver.openFileDescriptor(uri, "rw")
                        if (pfd != null) {
                            pfd.use { fd ->
                                mediaMuxer = MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                            }
                            muxerUri = uri
                            videoTrackIndex = -1
                            audioTrackIndex = -1
                            isStarted = false
                            AppLogger.i(TAG, "MediaMuxer initialized via MediaStore in public Movies: /sdcard/Movies/QuestCast/$fileName")
                            return
                        } else {
                            resolver.delete(uri, null, null)
                        }
                    } catch (inner: Exception) {
                        try { resolver.delete(uri, null, null) } catch (_: Exception) {}
                        throw inner
                    }
                }
            } catch (e: Exception) {
                AppLogger.w(TAG, "Failed to create MediaMuxer via MediaStore in Movies: ${e.message}")
            }
        }

        // 2. Direct File write fallback candidates (prioritizing /sdcard/Movies)
        val candidateDirs = mutableListOf<File>()
        candidateDirs.add(File("/sdcard/Movies"))
        candidateDirs.add(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "QuestCast"))
        candidateDirs.add(File("/sdcard/Download"))
        context?.getExternalFilesDir(Environment.DIRECTORY_MOVIES)?.let { candidateDirs.add(it) }
        context?.filesDir?.let { candidateDirs.add(it) }

        for (dir in candidateDirs) {
            try {
                if (!dir.exists()) {
                    dir.mkdirs()
                }
                val outputFile = File(dir, fileName)
                val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

                muxerOutputFile = outputFile
                mediaMuxer = muxer
                videoTrackIndex = -1
                audioTrackIndex = -1
                isStarted = false

                AppLogger.i(TAG, "MediaMuxer initialized directly to file at: ${outputFile.absolutePath}")
                return
            } catch (e: Exception) {
                AppLogger.w(TAG, "Could not initialize MediaMuxer at ${dir.absolutePath}: ${e.message}")
            }
        }

        AppLogger.e(TAG, "Failed to initialize MediaMuxer in any candidate directory!")
        mediaMuxer = null
    }

    fun setVideoFormat(format: MediaFormat) {
        synchronized(lock) {
            if (videoFormat == null) {
                videoFormat = format
                AppLogger.i(TAG, "MuxerManager received Video Format: $format")
                tryStartMuxerLocked()
            }
        }
    }

    // Subscribe to encoder output. The encoder's current output
    // format is forwarded to setVideoFormat as soon as it becomes
    // available, and every buffer is routed to writeVideoSample.
    fun attachVideoEncoder(encoder: VideoEncoder) {
        encoder.onEncodedSample = { buffer, bufferInfo ->
            val format = encoder.currentOutputFormat
            if (format != null) {
                setVideoFormat(format)
            }
            writeVideoSample(buffer, bufferInfo)
        }
    }

    fun setAudioFormat(format: MediaFormat) {
        synchronized(lock) {
            if (!isStarted) {
                audioFormat = format
                AppLogger.i(TAG, "MuxerManager received Audio Format: $format")
                tryStartMuxerLocked()
            }
        }
    }

    fun writeVideoSampleAsync(bytes: ByteArray, size: Int, ptsUs: Long, flags: Int) {
        if (!isWriterRunning || size <= 0 || size > bytes.size) return
        val task = obtainSampleTask(size)
        System.arraycopy(bytes, 0, task.data, 0, size)
        task.size = size
        task.ptsUs = ptsUs
        task.flags = flags
        task.isVideo = true
        if (!writeQueue.offer(task)) {
            recycleSampleTask(task)
            val now = System.currentTimeMillis()
            if (now - lastQueueDropLogMs >= 2000L) {
                lastQueueDropLogMs = now
                AppLogger.w(TAG, "MuxerManager writeQueue full, dropping video sample (size=$size)")
            }
        }
    }

    fun writeAudioSampleAsync(bytes: ByteArray, size: Int, ptsUs: Long, flags: Int) {
        if (!isWriterRunning || size <= 0 || size > bytes.size) return
        val task = obtainSampleTask(size)
        System.arraycopy(bytes, 0, task.data, 0, size)
        task.size = size
        task.ptsUs = ptsUs
        task.flags = flags
        task.isVideo = false
        if (!writeQueue.offer(task)) {
            recycleSampleTask(task)
            val now = System.currentTimeMillis()
            if (now - lastQueueDropLogMs >= 2000L) {
                lastQueueDropLogMs = now
                AppLogger.w(TAG, "MuxerManager writeQueue full, dropping audio sample (size=$size)")
            }
        }
    }

    fun attachAudioEncoder(encoder: AudioEncoder) {
        encoder.onEncodedSample = { buffer, bufferInfo ->
            val format = encoder.currentOutputFormat
            if (format != null) {
                setAudioFormat(format)
            }
            writeAudioSample(buffer, bufferInfo)
        }
    }

    private fun tryStartMuxerLocked() {
        if (isStarted) return
        val mux = mediaMuxer ?: return

        val vFormat = videoFormat
        val aFormat = audioFormat

        val elapsedTime = System.currentTimeMillis() - startTimeMs
        val readyToStart = if (expectAudio) {
            (vFormat != null && aFormat != null) || (vFormat != null && elapsedTime > 1500)
        } else {
            vFormat != null
        }

        if (readyToStart && vFormat != null) {
            try {
                videoTrackIndex = mux.addTrack(vFormat)
                if (aFormat != null) {
                    audioTrackIndex = mux.addTrack(aFormat)
                    AppLogger.i(TAG, "Added Audio Track index $audioTrackIndex to MediaMuxer")
                } else if (expectAudio) {
                    AppLogger.w(TAG, "Starting MediaMuxer without Audio track due to timeout or missing Audio format.")
                }

                mux.start()
                isStarted = true
                AppLogger.i(TAG, "MediaMuxer started successfully! Video track idx: $videoTrackIndex, Audio track idx: $audioTrackIndex")
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to start MediaMuxer", e)
            }
        }
    }

    fun writeVideoSample(buffer: ByteBuffer, bufferInfo: MediaCodec.BufferInfo) {
        synchronized(lock) {
            if (!isStarted) {
                tryStartMuxerLocked()
            }
            if (!isStarted || videoTrackIndex < 0) return

            val rawPtsUs = bufferInfo.presentationTimeUs
            if (rawPtsUs < 0L) {
                AppLogger.w(TAG, "Skipping video sample with negative PTS=${bufferInfo.presentationTimeUs}")
                return
            }

            val dupBuffer = buffer.duplicate()
            dupBuffer.position(bufferInfo.offset)
            dupBuffer.limit(bufferInfo.offset + bufferInfo.size)

            if (baseStartPtsUs < 0L) {
                baseStartPtsUs = rawPtsUs
                AppLogger.i(TAG, "MediaMuxer baseStartPtsUs locked to $rawPtsUs (via first video frame)")
            }

            var muxerPts = rawPtsUs - baseStartPtsUs
            if (muxerPts <= prevVideoPtsUs) {
                muxerPts = prevVideoPtsUs + 1_000L
            }
            prevVideoPtsUs = muxerPts

            val sampleInfo = MediaCodec.BufferInfo().apply {
                set(dupBuffer.position(), bufferInfo.size, muxerPts, bufferInfo.flags)
            }

            try {
                mediaMuxer?.writeSampleData(videoTrackIndex, dupBuffer, sampleInfo)
                videoFramesWritten++
            } catch (e: Exception) {
                AppLogger.e(TAG, "Error writing video sample to MediaMuxer", e)
            }
        }
    }

    fun writeAudioSample(buffer: ByteBuffer, bufferInfo: MediaCodec.BufferInfo) {
        synchronized(lock) {
            if (!isStarted) {
                tryStartMuxerLocked()
            }
            if (!isStarted || audioTrackIndex < 0) return

            val rawPtsUs = bufferInfo.presentationTimeUs
            if (rawPtsUs < 0L) {
                AppLogger.w(TAG, "Skipping audio sample with negative PTS=${bufferInfo.presentationTimeUs}")
                return
            }

            val dupBuffer = buffer.duplicate()
            dupBuffer.position(bufferInfo.offset)
            dupBuffer.limit(bufferInfo.offset + bufferInfo.size)

            if (baseStartPtsUs < 0L) {
                baseStartPtsUs = rawPtsUs
                AppLogger.i(TAG, "MediaMuxer baseStartPtsUs locked to $rawPtsUs (via first audio frame)")
            }

            var muxerPts = rawPtsUs - baseStartPtsUs
            if (muxerPts <= prevAudioPtsUs) {
                muxerPts = prevAudioPtsUs + 1_000L
            }
            prevAudioPtsUs = muxerPts

            val sampleInfo = MediaCodec.BufferInfo().apply {
                set(dupBuffer.position(), bufferInfo.size, muxerPts, bufferInfo.flags)
            }

            try {
                mediaMuxer?.writeSampleData(audioTrackIndex, dupBuffer, sampleInfo)
                audioFramesWritten++
            } catch (e: Exception) {
                AppLogger.e(TAG, "Error writing audio sample to MediaMuxer", e)
            }
        }
    }

    fun stop() {
        isWriterRunning = false
        val writerRef = writerThread
        if (writerRef != null && writerRef.isAlive && Thread.currentThread() != writerRef) {
            try {
                writerRef.join(2_000L)
            } catch (_: InterruptedException) {}
        }
        writerThread = null
        synchronized(lock) {
            if (isStarted) {
                try {
                    mediaMuxer?.stop()
                    mediaMuxer?.release()
                    mediaMuxer = null
                    isStarted = false

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && muxerUri != null && context != null) {
                        val values = ContentValues().apply {
                            put(MediaStore.Video.Media.IS_PENDING, 0)
                        }
                        context.contentResolver.update(muxerUri!!, values, null, null)
                        AppLogger.i(TAG, "MuxerManager stopped cleanly. Saved MP4 to public Movies (/sdcard/Movies/QuestCast/)! Video frames: $videoFramesWritten, Audio frames: $audioFramesWritten")
                    } else if (muxerOutputFile != null) {
                        val finalSize = muxerOutputFile?.length() ?: 0L
                        AppLogger.i(TAG, "MuxerManager stopped cleanly. Saved MP4 file size: $finalSize bytes at ${muxerOutputFile?.absolutePath} (Video frames: $videoFramesWritten, Audio frames: $audioFramesWritten)")

                        muxerOutputFile?.let { file ->
                            context?.let { ctx ->
                                MediaScannerConnection.scanFile(
                                    ctx,
                                    arrayOf(file.absolutePath),
                                    arrayOf("video/mp4"),
                                    null
                                )
                            }
                        }
                    }
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Error stopping MediaMuxer", e)
                    if (videoFramesWritten == 0) {
                        try {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && muxerUri != null && context != null) {
                                context.contentResolver.delete(muxerUri!!, null, null)
                                AppLogger.i(TAG, "Deleted pending MediaStore entry because no video frames were written.")
                            } else if (muxerOutputFile != null && muxerOutputFile!!.exists()) {
                                muxerOutputFile!!.delete()
                                AppLogger.i(TAG, "Deleted empty MP4 file because no video frames were written.")
                            }
                        } catch (delE: Exception) {
                            AppLogger.e(TAG, "Error deleting empty MP4 file", delE)
                        }
                    }
                }
            } else {
                try {
                    mediaMuxer?.release()
                    mediaMuxer = null
                } catch (e: Exception) {
                    // Ignore
                }
                cleanupEmptyOutputLocked()
                AppLogger.w(TAG, "MuxerManager released without stop() because it was never started.")
            }
        }
    }

    private fun cleanupEmptyOutputLocked() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && muxerUri != null && context != null) {
                context.contentResolver.delete(muxerUri!!, null, null)
                muxerUri = null
            } else if (muxerOutputFile != null && muxerOutputFile!!.exists()) {
                muxerOutputFile!!.delete()
                muxerOutputFile = null
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed to clean up empty muxer output: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "MuxerManager"
    }
}
