package com.pedro.common.base

import android.util.Log
import com.pedro.common.BitrateManager
import com.pedro.common.BufferPool
import com.pedro.common.ConnectChecker
import com.pedro.common.StreamBlockingQueue
import com.pedro.common.clone
import com.pedro.common.StreamingStatsMonitor
import com.pedro.common.frame.MediaFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds

abstract class BaseSender(
    protected val connectChecker: ConnectChecker,
    protected val TAG: String
) {

    @Volatile
    protected var running = false

    private val queue = StreamBlockingQueue(400)
    private val bufferPool = BufferPool()

    protected val audioFramesSent = AtomicLong(0)
    protected val videoFramesSent = AtomicLong(0)
    private val droppedAudioFrames = AtomicLong(0)
    private val droppedVideoFrames = AtomicLong(0)

    private val bitrateManager: BitrateManager = BitrateManager(connectChecker)
    private val streamingStatsMonitor: StreamingStatsMonitor = StreamingStatsMonitor(connectChecker)
    protected var isEnableLogs = true
    private var job: Job? = null

    // GPX R72 — the hold at sender start. The video and the audio thread both read and change it, so
    // [holdLock] covers each decision together with its enqueue: audio cannot see the hold ended
    // before the keyframe is in the queue. No other lock of this sender is taken inside it.
    private val holdLock = Any()
    private var holding = false
    private var heldVideoFrames = 0
    private var hasHeldTimestamp = false
    private var firstHeldTimestampUs = 0L
    private var lastHeldTimestampUs = 0L
    // the keyframe that ended the hold, until the first audio frame the filter lets through
    private var audioFloorUs: Long? = null

    @Volatile
    private var keyframeRequest: (() -> Unit)? = null
    protected val scope = CoroutineScope(Dispatchers.IO)

    protected val bytesSend = AtomicLong(0)
    protected val bytesSendPerSecond = AtomicLong(0)

    abstract fun setVideoInfo(sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?)
    abstract fun setAudioInfo(sampleRate: Int, isStereo: Boolean)
    protected abstract suspend fun onRun()
    protected abstract suspend fun stopImp(clear: Boolean = true)

    /** GPX R72 — whether this connection sends video. A sender with video off holds nothing. */
    protected open fun sendsVideo(): Boolean = true

    /**
     * GPX R72 — whether the packetizer can send a video frame now. One that drops every frame until
     * it has its parameter sets answers false until then, so the hold does not end on a keyframe that
     * would be thrown away. Read on the encoder's threads.
     */
    protected open fun canSendVideo(): Boolean = true

    /**
     * GPX R72 — [request] runs once in each [start], after the sender accepts frames and before the
     * send loop runs. It is called on the client's connect or read coroutine and must take no lock.
     */
    fun setKeyframeRequest(request: (() -> Unit)?) {
        keyframeRequest = request
    }

    fun sendMediaFrame(buffer: ByteBuffer, info: MediaFrame.Info, type: MediaFrame.Type) {
        if (!running) return
        val released = synchronized(holdLock) {
            when (type) {
                MediaFrame.Type.VIDEO -> sendVideoFrame(buffer, info)
                MediaFrame.Type.AUDIO -> {
                    sendAudioFrame(buffer, info)
                    null
                }
            }
        }
        if (released != null) Log.i(TAG, released)
    }

    // GPX R72 — returns the line to log when this frame ends the hold. Called under [holdLock].
    private fun sendVideoFrame(buffer: ByteBuffer, info: MediaFrame.Info): String? {
        if (!holding) {
            enqueue(buffer, info, MediaFrame.Type.VIDEO)
            return null
        }
        val timestamp = info.timestamp
        val canSend = canSendVideo()
        if (info.isKeyFrame && canSend) {
            val heldMs = if (hasHeldTimestamp) (timestamp - firstHeldTimestampUs).coerceAtLeast(0) / 1000 else 0
            // a full queue refuses it, and the hold stays for the next keyframe
            if (!enqueue(buffer, info, MediaFrame.Type.VIDEO)) return null
            holding = false
            audioFloorUs = timestamp
            return "First keyframe after holding $heldVideoFrames video frames ($heldMs ms)"
        }
        // The limit is measured on the held frames' own timestamps. A pause of the limit or more,
        // or a stamp behind the first one, starts the measurement again.
        val restart = !hasHeldTimestamp ||
            timestamp - lastHeldTimestampUs >= HOLD_LIMIT_US ||
            timestamp < firstHeldTimestampUs
        if (restart) {
            hasHeldTimestamp = true
            firstHeldTimestampUs = timestamp
        }
        lastHeldTimestampUs = timestamp
        if (canSend && timestamp - firstHeldTimestampUs >= HOLD_LIMIT_US) {
            if (!enqueue(buffer, info, MediaFrame.Type.VIDEO)) return null
            holding = false
            return "No keyframe within ${HOLD_LIMIT_US / 1000} ms, sending video without one " +
                "($heldVideoFrames frames held)"
        }
        heldVideoFrames++
        return null
    }

    // GPX R72 — sound does not go out before the picture. Called under [holdLock].
    private fun sendAudioFrame(buffer: ByteBuffer, info: MediaFrame.Info) {
        if (holding) return
        val floor = audioFloorUs
        if (floor != null) {
            // The queue orders by timestamp, so audio a little older than the keyframe would overtake
            // it. Audio older by the limit or more is a drifted clock, not a late frame, and passes.
            val behind = floor - info.timestamp
            if (behind > 0 && behind < HOLD_LIMIT_US) return
            audioFloorUs = null
        }
        enqueue(buffer, info, MediaFrame.Type.AUDIO)
    }

    private fun enqueue(buffer: ByteBuffer, info: MediaFrame.Info, type: MediaFrame.Type): Boolean {
        val data = bufferPool.acquire(buffer.limit())
        val mediaFrame = MediaFrame(buffer.clone(data), info, type)
        if (queue.trySend(mediaFrame)) return true
        bufferPool.release(mediaFrame.data)
        when (type) {
            MediaFrame.Type.VIDEO -> {
                Log.i(TAG, "Video frame discarded")
                droppedVideoFrames.incrementAndGet()
            }
            MediaFrame.Type.AUDIO -> {
                Log.i(TAG, "Audio frame discarded")
                droppedAudioFrames.incrementAndGet()
            }
        }
        return false
    }

    // GPX R72 — called under [holdLock].
    private fun armHold() {
        holding = sendsVideo()
        heldVideoFrames = 0
        hasHeldTimestamp = false
        audioFloorUs = null
    }

    // GPX R72 — a stop or an encoder reset on another thread can release the codec under the
    // request. A throw must not fail the connection: the hold then ends on a later keyframe or at
    // the limit.
    private fun requestKeyframeAtStart() {
        try {
            keyframeRequest?.invoke()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Keyframe request at sender start failed: ${e.message}")
        }
    }

    /**
     * Take the next frame from the queue, hand it to [consume] and recycle its buffer once
     * consumed. Senders must read frames only through this method, the buffer is reused right
     * after [consume] returns.
     */
    protected suspend fun consumeFrame(consume: suspend (MediaFrame) -> Unit) {
        val mediaFrame = runInterruptible { queue.take() }
        try {
            consume(mediaFrame)
        } finally {
            bufferPool.release(mediaFrame.data)
        }
    }

    suspend fun start() {
        running = false
        job?.cancelAndJoin()
        bitrateManager.reset()
        // GPX R72 — together, so a frame left over from the last run is either cleared here or meets
        // the armed hold
        synchronized(holdLock) {
            armHold()
            queue.clear { bufferPool.release(it.data) }
        }
        streamingStatsMonitor.reset()
        running = true
        // GPX R72 — after running, so the keyframe that answers is not thrown away
        requestKeyframeAtStart()
        job = scope.launch {
            val bitrateTask = async {
                while (scope.isActive && running) {
                    try {
                        val bytesThisSecond = bytesSendPerSecond.getAndSet(0)
                        //bytes to bits
                        bitrateManager.calculateBitrate(bytesThisSecond * 8)
                        streamingStatsMonitor.collect(
                            queueBytesOut = queue.getTotalSize(),
                            bytesOutPerSecond = bytesThisSecond,
                            totalBytesOut = bytesSend.get(),
                            smoothedBitrate = bitrateManager.getSmoothedBitrate(),
                            queueCongestionPercent = queueUsagePercent(),
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        //never let a reporting failure (e.g. no Main dispatcher, checker callback
                        //throwing) take down the send loop
                        Log.e(TAG, "bitrate/stats reporting failed", e)
                    }
                    delay(timeMillis = 1000)
                }
            }
            onRun()
        }
    }

    suspend fun stop(clear: Boolean = true, unlockNeeded: suspend () -> Unit = {}) {
        running = false
        stopImp(clear)
        resetSentAudioFrames()
        resetSentVideoFrames()
        resetDroppedAudioFrames()
        resetDroppedVideoFrames()
        resetBytesSend()
        val stopped = withTimeoutOrNull(1000.milliseconds) { job?.cancelAndJoin() } != null
        if (!stopped) {
            unlockNeeded()
            withTimeoutOrNull(1000.milliseconds) { job?.cancelAndJoin() }
        }
        job = null
        queue.clear { bufferPool.release(it.data) }
        bufferPool.clear()
    }

    @Throws(IllegalArgumentException::class)
    fun hasCongestion(percentUsed: Float = 20f): Boolean {
        if (percentUsed !in 0.0..100.0) throw IllegalArgumentException("the value must be in range 0 to 100")
        return queueUsagePercent() >= percentUsed
    }

    private fun queueUsagePercent(): Float {
        val size = queue.getSize().toFloat()
        val remaining = queue.remainingCapacity().toFloat()
        val capacity = size + remaining
        return if (capacity <= 0f) 0f else (size / capacity) * 100f
    }

    fun resizeCache(newSize: Int) {
        if (newSize < queue.getSize()) {
            throw RuntimeException("Can't fit current cache inside new cache size")
        }
        queue.capacity = newSize
    }

    fun getCacheSize(): Int = queue.capacity

    fun getItemsInCache(): Int = queue.getSize()

    fun getQueueBytesOut(): Long = queue.getTotalSize()

    fun clearCache() {
        queue.clear { bufferPool.release(it.data) }
    }

    fun getSentAudioFrames(): Long = audioFramesSent.get()

    fun getSentVideoFrames(): Long = videoFramesSent.get()

    fun getDroppedAudioFrames(): Long = droppedAudioFrames.get()

    fun getDroppedVideoFrames(): Long = droppedVideoFrames.get()

    fun getBytesSend(): Long = bytesSend.get()

    fun resetSentAudioFrames() {
        audioFramesSent.set(0)
    }

    fun resetSentVideoFrames() {
        videoFramesSent.set(0)
    }

    fun resetDroppedAudioFrames() {
        droppedAudioFrames.set(0)
    }

    fun resetDroppedVideoFrames() {
        droppedVideoFrames.set(0)
    }

    fun setLogs(enable: Boolean) {
        isEnableLogs = enable
    }

    fun setBitrateExponentialFactor(factor: Float) {
        bitrateManager.exponentialFactor = factor
    }

    fun getBitrateExponentialFactor() = bitrateManager.exponentialFactor

    fun setDelay(delay: Long) {
        queue.setCacheTime(delay)
    }

    fun resetBytesSend() {
        bytesSend.set(0)
    }

    private companion object {
        // GPX R72 — how long video is held for a keyframe. A fixed limit, not a setting: it acts
        // only when the keyframe the sender asked for has not come.
        const val HOLD_LIMIT_US = 2_000_000L
    }
}