package com.shilapi.xcertplay.media

import android.os.Build
import android.view.Surface
import com.shilapi.xcertplay.airplay.VideoCodec
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

internal sealed interface VideoJob {
    data class Config(val codec: VideoCodec, val codecData: ByteArray) : VideoJob
    data class Frame(val nalus: ByteArray, val receivedNs: Long = System.nanoTime()) : VideoJob
    data class SurfaceChanged(val surface: Surface?) : VideoJob
    data object Resync : VideoJob
}

/** Do not resume dependent pictures after losing a reference frame. */
internal class VideoReferenceChain {
    var needsKeyFrame = true
        private set
    fun reset() { needsKeyFrame = true }
    fun accepts(bytes: ByteArray, codec: VideoCodec): Boolean =
        !needsKeyFrame || MediaCodecSupport.isRandomAccess(bytes, codec)
    fun onQueued() { needsKeyFrame = false }
}

/** Limit latency and memory without ever dropping a reference frame silently. */
internal class VideoDecodeQueue(
    // Wi-Fi delivers frames in bursts after a radio gap; the decoder's 800 ms age check bounds latency.
    private val maxFrames: Int = 60,
    private val maxBytes: Int = 8 * 1024 * 1024,
) {
    private val jobs = LinkedBlockingQueue<VideoJob>()

    @Synchronized fun offer(job: VideoJob) {
        if (job is VideoJob.Frame) {
            // Count in place: filterIsInstance allocated a list on every frame, which adds GC
            // pressure on KitKat devices.
            var frames = 0
            var bytes = 0L
            for (queued in jobs) {
                if (queued is VideoJob.Frame) {
                    frames++
                    bytes += queued.nalus.size
                }
            }
            if (frames >= maxFrames || bytes + job.nalus.size > maxBytes) {
                discardFramesLocked()
                jobs.offer(VideoJob.Resync)
            }
            // A single oversized frame is also a lost reference chain.
            if (job.nalus.size > maxBytes) return
        }
        jobs.offer(job)
    }

    @Synchronized fun discardFrames() {
        discardFramesLocked()
    }

    private fun discardFramesLocked() {
        // Collection.removeIf is API 24: iterate with the weakly consistent iterator instead.
        val iterator = jobs.iterator()
        while (iterator.hasNext()) {
            when (iterator.next()) {
                is VideoJob.Frame, is VideoJob.Resync -> iterator.remove()
                else -> Unit
            }
        }
    }

    fun poll(timeoutMillis: Long): VideoJob? = jobs.poll(timeoutMillis, TimeUnit.MILLISECONDS)

    companion object {
        // Old i.MX6 SoCs have little RAM and slow CPU: keep a much shallower queue and byte budget so
        // latency stays low instead of buffering half a second of stale pictures.
        private const val LEGACY_MAX_FRAMES = 16
        private const val LEGACY_MAX_BYTES = 2 * 1024 * 1024

        fun forDevice(): VideoDecodeQueue =
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.KITKAT) {
                VideoDecodeQueue(maxFrames = LEGACY_MAX_FRAMES, maxBytes = LEGACY_MAX_BYTES)
            } else {
                VideoDecodeQueue()
            }
    }
}

/** Drain output while waiting for input: full output buffers can otherwise starve input forever. */
internal object VideoInputPump {
    fun acquire(
        running: () -> Boolean,
        drain: () -> Unit,
        dequeue: () -> Int,
        nanoTime: () -> Long = System::nanoTime,
        timeoutNs: Long = TimeUnit.MILLISECONDS.toNanos(500),
    ): Int {
        val start = nanoTime()
        while (running()) {
            drain()
            val index = dequeue()
            if (index >= 0) return index
            if (nanoTime() - start >= timeoutNs) break
        }
        return -1
    }
}