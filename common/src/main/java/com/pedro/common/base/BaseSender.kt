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
    // before the keyframe is in the queue. Inside it only the pool's and the queue's own locks are
    // taken, and no callback runs. Clearing the queue takes it too.
    private val holdLock = Any()
    private var holding = false
    private var heldVideoFrames = 0
    private var hasHeldTimestamp = false
    private var firstHeldTimestampUs = 0L
    private var lastHeldTimestampUs = 0L
    // GPX R75 — the first video frame held since start, for the log line only. The limit never reads it:
    // [firstHeldTimestampUs] restarts when the sender could not send, this one does not.
    private var hasFirstSeenTimestamp = false
    private var firstSeenTimestampUs = 0L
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

    /**
     * GPX R72 — whether this connection sends video. A sender with video off holds nothing. Runs under
     * the hold's lock, so an override must not block or call out.
     */
    protected open fun sendsVideo(): Boolean = true

    /**
     * GPX R72 — whether the packetizer can send a video frame now. One that drops every frame until
     * it has its parameter sets answers false until then, so the hold does not end on a keyframe that
     * would be thrown away. Runs on the encoder's threads under the hold's lock, so an override must
     * not block or call out.
     */
    protected open fun canSendVideo(): Boolean = true

    /**
     * GPX R72 — [request] runs once in each [start], after the sender accepts frames and before the
     * send loop runs. It is called on the client's connect or read coroutine and must take no lock.
     */
    fun setKeyframeRequest(request: (() -> Unit)?) {
        keyframeRequest = request
    }

    // GPX R72 — each frame is judged and queued under [holdLock]; the line it produces is logged
    // outside it
    fun sendMediaFrame(buffer: ByteBuffer, info: MediaFrame.Info, type: MediaFrame.Type) {
        if (!running) return
        val line = synchronized(holdLock) {
            when (type) {
                MediaFrame.Type.VIDEO -> sendVideoFrame(buffer, info)
                MediaFrame.Type.AUDIO -> sendAudioFrame(buffer, info)
            }
        }
        if (line != null) Log.i(TAG, line)
    }

    // GPX R72 — returns a line to log, or null. Called under [holdLock].
    private fun sendVideoFrame(buffer: ByteBuffer, info: MediaFrame.Info): String? {
        if (!holding) return enqueue(buffer, info, MediaFrame.Type.VIDEO)
        val timestamp = info.timestamp
        val canSend = canSendVideo()
        if (!hasFirstSeenTimestamp) {
            hasFirstSeenTimestamp = true
            firstSeenTimestampUs = timestamp
        }
        if (info.isKeyFrame && canSend) {
            val heldMs = (timestamp - firstSeenTimestampUs).coerceAtLeast(0) / 1000
            // a full queue refuses it, and the hold stays for the next keyframe
            enqueue(buffer, info, MediaFrame.Type.VIDEO)?.let { return it }
            holding = false
            audioFloorUs = timestamp
            return "First keyframe after holding $heldVideoFrames video frames ($heldMs ms)"
        }
        // Frames the sender cannot send do not count towards the limit, so once its parameter sets
        // arrive the next keyframe still gets the whole limit.
        if (!canSend) {
            hasHeldTimestamp = false
            heldVideoFrames++
            return null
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
        if (timestamp - firstHeldTimestampUs >= HOLD_LIMIT_US) {
            enqueue(buffer, info, MediaFrame.Type.VIDEO)?.let { return it }
            holding = false
            return "No keyframe within ${HOLD_LIMIT_US / 1000} ms, sending video without one " +
                "($heldVideoFrames frames held)"
        }
        heldVideoFrames++
        return null
    }

    // GPX R72 — sound does not go out before the picture. Called under [holdLock].
    private fun sendAudioFrame(buffer: ByteBuffer, info: MediaFrame.Info): String? {
        if (holding) return null
        val floor = audioFloorUs
        if (floor != null) {
            // The queue orders by timestamp, so audio a little older than the keyframe would overtake
            // it. Audio older by the limit or more is a drifted clock, not a late frame, and passes.
            val behind = floor - info.timestamp
            if (behind > 0 && behind < HOLD_LIMIT_US) return null
            audioFloorUs = null
        }
        return enqueue(buffer, info, MediaFrame.Type.AUDIO)
    }

    // GPX R72 — null when the queue took the frame, otherwise the line to log
    private fun enqueue(buffer: ByteBuffer, info: MediaFrame.Info, type: MediaFrame.Type): String? {
        val data = bufferPool.acquire(buffer.limit())
        val mediaFrame = MediaFrame(buffer.clone(data), info, type)
        if (queue.trySend(mediaFrame)) return null
        bufferPool.release(mediaFrame.data)
        return when (type) {
            MediaFrame.Type.VIDEO -> {
                droppedVideoFrames.incrementAndGet()
                "Video frame discarded"
            }
            MediaFrame.Type.AUDIO -> {
                droppedAudioFrames.incrementAndGet()
                "Audio frame discarded"
            }
        }
    }

    // GPX R72 — under [holdLock]: with a delay cache set, a clear that lands inside a trySend would
    // leave it waiting on an emptied cache
    private fun clearQueue() {
        synchronized(holdLock) { queue.clear { bufferPool.release(it.data) } }
    }

    // GPX R72 — called under [holdLock].
    private fun armHold() {
        holding = sendsVideo()
        heldVideoFrames = 0
        hasHeldTimestamp = false
        hasFirstSeenTimestamp = false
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
            clearQueue()
        }
        streamingStatsMonitor.reset()
        running = true
        // GPX R72 — after running, so the keyframe that answers is not thrown away
        requestKeyframeAtStart()
        // GPX R81 — the send loop's failure answers carry the tag of the connect that started it
        job = scope.launch(ConnectTag.element(ConnectTag.current())) {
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
        clearQueue()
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
        clearQueue()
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