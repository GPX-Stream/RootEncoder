package com.pedro.common.base

import com.pedro.common.ConnectChecker
import com.pedro.common.frame.MediaFrame
import com.pedro.common.removeInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The sender copies each frame into a pooled array bigger than the frame itself. These tests lock
 * the shape of the resulting buffer so the packetizers keep behaving like they did with a copy.
 */
class BaseSenderTest {

  private class FakeSender: BaseSender(Mockito.mock(ConnectChecker::class.java), "FakeSender") {
    // GPX R72 — what the hold asks a sender
    var videoOn = true
    var packetizerReady = true
    var whileJudging: () -> Unit = {}
    // GPX R75 — runs inside start()'s lock section, between the arming and the clear
    var whileArming: () -> Unit = {}
    override fun sendsVideo(): Boolean {
      whileArming()
      return videoOn
    }
    override fun canSendVideo(): Boolean {
      whileJudging()
      return packetizerReady
    }
    override fun setVideoInfo(sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) {}
    override fun setAudioInfo(sampleRate: Int, isStereo: Boolean) {}
    override suspend fun onRun() {}
    override suspend fun stopImp(clear: Boolean) {}

    //consumeFrame is the only way senders read frames, use it to inspect what was enqueued
    suspend fun consumeOne(block: (MediaFrame) -> Unit) = consumeFrame { block(it) }
    fun forceRunning() { running = true }
  }

  private fun ByteBuffer.readAll(): ByteArray = ByteArray(remaining()).also { duplicate().get(it) }

  @Test
  fun `GIVEN a frame WHEN send THEN the buffer capacity is the frame size not the pooled size`() = runBlocking {
    val sender = FakeSender()
    sender.forceRunning()
    val frame = byteArrayOf(0, 0, 0, 1, 101, 1, 2, 3, 4, 5)

    sender.sendMediaFrame(ByteBuffer.wrap(frame), MediaFrame.Info(0, frame.size, 0, true), MediaFrame.Type.VIDEO)

    sender.consumeOne { mediaFrame ->
      val data = mediaFrame.data
      //the pooled array is 1024 bytes, nothing beyond the frame may be reachable
      assertEquals(frame.size, data.capacity())
      assertEquals(0, data.position())
      assertEquals(frame.size, data.limit())
      assertArrayEquals(frame, data.readAll())
    }
  }

  @Test
  fun `GIVEN a frame WHEN removeInfo THEN return the same bytes than the source`() = runBlocking {
    val sender = FakeSender()
    sender.forceRunning()
    val frame = byteArrayOf(0, 0, 0, 1, 101, 9, 8, 7)

    sender.sendMediaFrame(ByteBuffer.wrap(frame), MediaFrame.Info(0, frame.size, 0, true), MediaFrame.Type.VIDEO)

    sender.consumeOne { mediaFrame ->
      val fixedBuffer = mediaFrame.data.removeInfo(mediaFrame.info)
      assertArrayEquals(frame, fixedBuffer.readAll())
    }
  }

  @Test
  fun `GIVEN a buffer with offset WHEN removeInfo THEN the frame is not shifted twice`() = runBlocking {
    val sender = FakeSender()
    sender.forceRunning()
    val prefix = byteArrayOf(0x55, 0x55, 0x55, 0x55)
    val frame = byteArrayOf(0, 0, 0, 1, 101, 9, 8, 7)
    //MediaCodec hands the buffer positioned at the offset reported in the info
    val buffer = ByteBuffer.wrap(prefix.plus(frame))
    buffer.position(prefix.size)

    sender.sendMediaFrame(buffer, MediaFrame.Info(prefix.size, frame.size, 0, true), MediaFrame.Type.VIDEO)

    sender.consumeOne { mediaFrame ->
      //the copy keeps the absolute offsets, so the whole buffer is still there
      assertEquals(prefix.size + frame.size, mediaFrame.data.capacity())
      assertEquals(0, mediaFrame.data.position())
      //removeInfo skips the prefix once, not twice
      val fixedBuffer = mediaFrame.data.removeInfo(mediaFrame.info)
      assertArrayEquals(frame, fixedBuffer.readAll())
    }
  }

  @Test
  fun `GIVEN a buffer with offset WHEN send THEN produce the same bytes than a plain copy`() = runBlocking {
    val sender = FakeSender()
    sender.forceRunning()
    val source = byteArrayOf(0x55, 0x55, 0x55, 0x55, 0, 0, 0, 1, 101, 9, 8, 7)
    val buffer = ByteBuffer.wrap(source)
    buffer.position(4)

    sender.sendMediaFrame(buffer, MediaFrame.Info(4, source.size - 4, 0, true), MediaFrame.Type.VIDEO)

    sender.consumeOne { mediaFrame ->
      //the old path was ByteBuffer.wrap(toByteArray()), copying from absolute 0
      val expected = ByteBuffer.wrap(source.copyOf())
      val pooled = mediaFrame.data
      assertEquals(expected.capacity(), pooled.capacity())
      assertEquals(expected.position(), pooled.position())
      assertEquals(expected.limit(), pooled.limit())
      assertArrayEquals(source, pooled.readAll())
    }
  }

  @Test
  fun `GIVEN a recycled dirty buffer WHEN send a smaller frame THEN stale bytes are unreachable`() = runBlocking {
    val sender = FakeSender()
    sender.forceRunning()
    //first frame fills a 1024 pooled array with a byte we must never see again
    val big = ByteArray(600) { 0xFF.toByte() }
    sender.sendMediaFrame(ByteBuffer.wrap(big), MediaFrame.Info(0, big.size, 0, true), MediaFrame.Type.VIDEO)
    var firstArray: ByteArray? = null
    //consuming it recycles the pooled array
    sender.consumeOne { firstArray = it.data.array() }

    val small = byteArrayOf(1, 2, 3)
    sender.sendMediaFrame(ByteBuffer.wrap(small), MediaFrame.Info(0, small.size, 0, false), MediaFrame.Type.VIDEO)

    sender.consumeOne { mediaFrame ->
      //same underlying array reused, but capped to the new frame
      assertSame(firstArray, mediaFrame.data.array())
      assertEquals(small.size, mediaFrame.data.capacity())
      assertArrayEquals(small, mediaFrame.data.readAll())
    }
  }

  @Test
  fun `GIVEN an info bigger than the frame WHEN removeInfo THEN do not expose stale bytes`() = runBlocking {
    val sender = FakeSender()
    sender.forceRunning()
    val big = ByteArray(600) { 0xFF.toByte() }
    sender.sendMediaFrame(ByteBuffer.wrap(big), MediaFrame.Info(0, big.size, 0, true), MediaFrame.Type.VIDEO)
    sender.consumeOne { }

    val small = byteArrayOf(1, 2, 3)
    //a malformed info asking for more bytes than the frame has
    sender.sendMediaFrame(ByteBuffer.wrap(small), MediaFrame.Info(0, 500, 0, false), MediaFrame.Type.VIDEO)

    sender.consumeOne { mediaFrame ->
      val fixedBuffer = mediaFrame.data.removeInfo(mediaFrame.info)
      //truncated to the real frame instead of reading into the previous one
      assertEquals(small.size, fixedBuffer.remaining())
      assertArrayEquals(small, fixedBuffer.readAll())
    }
  }

  private fun BaseSender.offer(type: MediaFrame.Type, timestamp: Long, isKeyFrame: Boolean = false) {
    val frame = byteArrayOf(0, 0, 0, 1, 101, 1, 2, 3)
    sendMediaFrame(ByteBuffer.wrap(frame), MediaFrame.Info(0, frame.size, timestamp, isKeyFrame), type)
  }

  // GPX R72 — the connect finishes after a keyframe has gone by, so the first frame offered is a delta
  @Test
  fun `a sender started after the keyframe does not send a delta frame first`() = runBlocking {
    val sender = FakeSender()
    sender.start()
    try {
      sender.offer(MediaFrame.Type.VIDEO, 1)
      sender.offer(MediaFrame.Type.VIDEO, 2, isKeyFrame = true)
      sender.offer(MediaFrame.Type.VIDEO, 3)

      sender.consumeOne { assertEquals(2L, it.info.timestamp) }
    } finally {
      sender.stop()
    }
  }

  // GPX R72 — no sound before the picture, and none stamped earlier than the first picture
  @Test
  fun `audio during the hold or stamped before the keyframe is not sent`() = runBlocking {
    val sender = FakeSender()
    sender.start()
    try {
      sender.offer(MediaFrame.Type.AUDIO, 1)
      sender.offer(MediaFrame.Type.VIDEO, 10, isKeyFrame = true)
      sender.offer(MediaFrame.Type.AUDIO, 9)
      sender.offer(MediaFrame.Type.AUDIO, 11)

      assertEquals(2, sender.getItemsInCache())
      sender.consumeOne { assertEquals(10L, it.info.timestamp) }
      sender.consumeOne { assertEquals(11L, it.info.timestamp) }
    } finally {
      sender.stop()
    }
  }

  private fun withStartedSender(configure: FakeSender.() -> Unit = {}, block: suspend (FakeSender) -> Unit) = runBlocking {
    val sender = FakeSender().apply(configure)
    sender.start()
    try {
      block(sender)
    } finally {
      sender.stop()
    }
  }

  private suspend fun FakeSender.queuedTimestamps(): List<Long> {
    val stamps = mutableListOf<Long>()
    repeat(getItemsInCache()) { consumeOne { stamps.add(it.info.timestamp) } }
    return stamps
  }

  private fun FakeSender.video(timestamp: Long, isKeyFrame: Boolean = false) =
    offer(MediaFrame.Type.VIDEO, timestamp, isKeyFrame)

  private fun FakeSender.audio(timestamp: Long) = offer(MediaFrame.Type.AUDIO, timestamp)

  @Test
  fun `with no video, audio is not sent however long its stamps run`() = withStartedSender { sender ->
    (0L..10L).forEach { sender.audio(it * 1_000_000) }

    assertEquals(0, sender.getItemsInCache())
    assertEquals(0L, sender.getDroppedAudioFrames())
  }

  @Test
  fun `held frames are not counted as dropped`() = withStartedSender { sender ->
    sender.video(1)
    sender.audio(2)

    assertEquals(0L, sender.getDroppedVideoFrames())
    assertEquals(0L, sender.getDroppedAudioFrames())
  }

  @Test
  fun `the audio filter ends at the first audio it lets through`() = withStartedSender { sender ->
    sender.video(5_000_000, isKeyFrame = true)
    sender.audio(4_999_000)
    sender.audio(5_000_000)
    sender.audio(4_999_500)

    assertEquals(3, sender.getItemsInCache())
    assertEquals(listOf(4_999_500L), sender.queuedTimestamps().filter { it != 5_000_000L })
  }

  @Test
  fun `audio behind the keyframe by the limit or more passes`() = withStartedSender { sender ->
    sender.video(5_000_000, isKeyFrame = true)
    sender.audio(3_000_001)
    sender.audio(3_000_000)

    assertEquals(listOf(3_000_000L, 5_000_000L), sender.queuedTimestamps())
  }

  @Test
  fun `delta frames are held until their stamps span the limit and sent from there`() = withStartedSender { sender ->
    sender.video(1_000_000)
    sender.video(2_000_000)
    sender.video(2_999_999)
    assertEquals(0, sender.getItemsInCache())

    sender.video(3_000_000)
    sender.video(3_033_000)
    sender.audio(10)

    // video and audio then flow as they come, with no audio filter
    assertEquals(listOf(10L, 3_000_000L, 3_033_000L), sender.queuedTimestamps())
  }

  @Test
  fun `a first held frame stamped zero still reaches the limit`() = withStartedSender { sender ->
    sender.video(0)
    sender.video(1_000_000)
    sender.video(2_000_000)

    assertEquals(listOf(2_000_000L), sender.queuedTimestamps())
  }

  @Test
  fun `a pause of the limit or more starts the measurement again`() = withStartedSender { sender ->
    sender.video(1_000_000)
    sender.video(3_000_000)
    sender.video(4_500_000)

    assertEquals(0, sender.getItemsInCache())
    sender.video(5_000_000)
    assertEquals(listOf(5_000_000L), sender.queuedTimestamps())
  }

  @Test
  fun `a stamp behind the first held one starts the measurement again`() = withStartedSender { sender ->
    sender.video(9_000_000)
    sender.video(1_000_000)
    sender.video(2_999_000)
    assertEquals(0, sender.getItemsInCache())

    sender.video(3_000_000)
    assertEquals(listOf(3_000_000L), sender.queuedTimestamps())
  }

  @Test
  fun `a sender that cannot send video stays held past the limit`() =
    withStartedSender({ packetizerReady = false }) { sender ->
      sender.video(1, isKeyFrame = true)
      sender.video(1_000_000)
      sender.video(2_000_000)
      sender.video(3_500_000)
      sender.audio(3_500_001)
      assertEquals(0, sender.getItemsInCache())

      sender.packetizerReady = true
      sender.video(3_600_000, isKeyFrame = true)
      assertEquals(listOf(3_600_000L), sender.queuedTimestamps())
    }

  @Test
  fun `held frames the sender cannot send do not count towards the limit`() =
    withStartedSender({ packetizerReady = false }) { sender ->
      sender.video(1, isKeyFrame = true)
      sender.video(1_500_000)
      sender.video(3_000_000)
      sender.packetizerReady = true
      sender.video(3_033_000)
      assertEquals(0, sender.getItemsInCache())

      sender.video(3_066_000, isKeyFrame = true)
      assertEquals(listOf(3_066_000L), sender.queuedTimestamps())
    }

  // GPX R72 — a frame still being queued when the next start() comes is cleared with the old run
  @Test
  fun `a frame being queued while start clears does not reach the new connection`() = withStartedSender { sender ->
    val judging = CountDownLatch(1)
    val release = CountDownLatch(1)
    sender.whileJudging = {
      judging.countDown()
      release.await(10, TimeUnit.SECONDS)
    }
    val frameThread = thread { sender.video(1, isKeyFrame = true) }
    assertTrue(judging.await(10, TimeUnit.SECONDS))
    val startThread = thread { runBlocking { sender.start() } }
    val end = System.currentTimeMillis() + 10_000
    while (startThread.state != Thread.State.BLOCKED && System.currentTimeMillis() < end) Thread.sleep(5)
    assertEquals(Thread.State.BLOCKED, startThread.state)

    release.countDown()
    frameThread.join(10_000)
    startThread.join(10_000)
    sender.whileJudging = {}
    sender.video(2)

    assertEquals(0, sender.getItemsInCache())
  }

  @Test
  fun `a keyframe the full queue refuses leaves the hold armed`() = withStartedSender { sender ->
    sender.resizeCache(0)
    sender.video(1, isKeyFrame = true)
    sender.resizeCache(400)
    sender.video(2)
    sender.audio(3)

    assertEquals(0, sender.getItemsInCache())
    assertEquals(1L, sender.getDroppedVideoFrames())
  }

  @Test
  fun `a sender with video off sends audio at once`() = withStartedSender({ videoOn = false }) { sender ->
    sender.audio(1)

    assertEquals(listOf(1L), sender.queuedTimestamps())
  }

  @Test
  fun `a stop and a new start arm the hold again`() = withStartedSender { sender ->
    sender.video(1, isKeyFrame = true)
    sender.stop()
    sender.start()
    sender.video(2)
    sender.audio(3)

    assertEquals(0, sender.getItemsInCache())
  }

  @Test
  fun `the keyframe request runs once per start and its answer is accepted`() = runBlocking {
    val sender = FakeSender()
    var requests = 0
    sender.setKeyframeRequest {
      requests++
      sender.video(requests.toLong(), isKeyFrame = true)
    }
    try {
      sender.start()
      assertEquals(1, requests)
      assertEquals(listOf(1L), sender.queuedTimestamps())

      sender.stop()
      sender.start()
      assertEquals(2, requests)
      assertEquals(listOf(2L), sender.queuedTimestamps())
    } finally {
      sender.stop()
    }
  }

  @Test
  fun `a keyframe request that throws leaves the sender running`() = withStartedSender(
    { setKeyframeRequest { throw NullPointerException("codec released") } }
  ) { sender ->
    sender.video(1, isKeyFrame = true)

    assertEquals(listOf(1L), sender.queuedTimestamps())
  }

  // GPX R75 — a frame that passed the running check before start() cleared it can only take the lock
  // after the clear. start() is parked inside its lock section by the hook in sendsVideo(), and
  // forceRunning() puts the sender in the state such a frame saw.
  @Test
  fun `a frame that reaches the lock after start clears meets the armed hold`() = withStartedSender { sender ->
    sender.video(1, isKeyFrame = true)
    val arming = CountDownLatch(1)
    val release = CountDownLatch(1)
    sender.whileArming = {
      sender.forceRunning()
      arming.countDown()
      release.await(10, TimeUnit.SECONDS)
    }
    val startThread = thread { runBlocking { sender.start() } }
    assertTrue(arming.await(10, TimeUnit.SECONDS))
    val frameThread = thread { sender.video(2) }
    val end = System.currentTimeMillis() + 10_000
    while (frameThread.state != Thread.State.BLOCKED && System.currentTimeMillis() < end) Thread.sleep(5)
    assertEquals(Thread.State.BLOCKED, frameThread.state)
    sender.whileArming = {}

    release.countDown()
    startThread.join(10_000)
    frameThread.join(10_000)

    assertEquals("the old run's keyframe is cleared and the delta frame is held", 0, sender.getItemsInCache())
    assertEquals(0L, sender.getDroppedVideoFrames())
  }

  // GPX R75 — the line reports how long video was held, also when the sender could not send
  // video for part of that time
  @Test
  fun `the first keyframe line reports the held time after frames the sender could not send`() {
    val lines = mutableListOf<String>()
    Mockito.mockStatic(android.util.Log::class.java).use { log ->
      log.`when`<Int> { android.util.Log.i(Mockito.anyString(), Mockito.anyString()) }.thenAnswer {
        lines.add(it.getArgument(1))
        0
      }
      withStartedSender({ packetizerReady = false }) { sender ->
        sender.video(1_000_000)
        sender.video(1_500_000)
        sender.packetizerReady = true
        sender.video(2_000_000)
        sender.video(3_000_000, isKeyFrame = true)
      }
    }

    assertEquals(
      listOf("First keyframe after holding 3 video frames (2000 ms)"),
      lines.filter { it.startsWith("First keyframe") },
    )
  }
}
