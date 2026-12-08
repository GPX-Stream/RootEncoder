package com.pedro.library.base.recording

import android.media.MediaCodec
import android.media.MediaFormat
import com.pedro.common.frame.MediaFrame
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The controller copies each frame into a pooled buffer before handing it to the muxer. These
 * tests lock the shape of that buffer and that it goes back to the pool once written.
 */
class AsyncBaseRecordControllerTest {

  private class FakeRecordController: AsyncBaseRecordController() {
    val written = mutableListOf<Pair<ByteArray, Int>>()
    var latch = CountDownLatch(1)
    //what the real muxers do inside startRecordImp, like creating the MediaMuxer
    var onStartRecordImp: () -> Unit = {}
    @Volatile
    private var startingRecord = false
    val writtenWhileStarting = AtomicInteger(0)
    val times = java.util.concurrent.CopyOnWriteArrayList<Pair<MediaFrame.Type, Long>>()

    override fun startRecordImp(fd: FileDescriptor, listener: RecordController.Listener?, tracks: RecordController.RecordTracks) {}
    override fun startRecordImp(path: String, listener: RecordController.Listener?, tracks: RecordController.RecordTracks) {
      startingRecord = true
      onStartRecordImp()
      startingRecord = false
    }
    override fun stopRecordImp() {}
    override fun setVideoFormat(videoFormat: MediaFormat) {}
    override fun setAudioFormat(audioFormat: MediaFormat) {}
    override fun resetFormats() {}

    override suspend fun onWriteFrame(frame: MediaFrame) {
      if (startingRecord) writtenWhileStarting.incrementAndGet()
      //keep the array identity and the capacity, the buffer itself is recycled right after
      written.add(frame.data.array() to frame.data.capacity())
      times.add(frame.type to frame.info.timestamp)
    }

    override fun onFrameRecycled() {
      latch.countDown()
    }

    fun start() {
      recordStatus = RecordController.Status.RECORDING
      startRecord("fake", null, RecordController.RecordTracks.ALL)
      recordStatus = RecordController.Status.RECORDING
    }

    fun awaitFrames(count: Int) {
      assertTrue(latch.await(1000, TimeUnit.MILLISECONDS))
      latch = CountDownLatch(count)
    }
  }

  private fun bufferInfoOf(size: Int, timeUs: Long = 0) = MediaCodec.BufferInfo().apply {
    offset = 0
    this.size = size
    presentationTimeUs = timeUs
    flags = MediaCodec.BUFFER_FLAG_KEY_FRAME
  }

  @Test
  fun `GIVEN a frame WHEN record THEN the muxer gets a buffer capped to the frame size`() {
    val controller = FakeRecordController()
    controller.latch = CountDownLatch(1)
    controller.start()

    val frame = ByteArray(300) { it.toByte() }
    controller.recordVideo(ByteBuffer.wrap(frame), bufferInfoOf(frame.size))
    controller.awaitFrames(1)
    controller.stopRecord()

    assertEquals(1, controller.written.size)
    //the pooled array is 1024 bytes, the muxer must only reach the frame
    assertEquals(frame.size, controller.written[0].second)
  }

  @Test
  fun `GIVEN two frames WHEN record THEN the second reuses the array of the first`() {
    val controller = FakeRecordController()
    controller.latch = CountDownLatch(1)
    controller.start()

    val first = ByteArray(600) { 0xFF.toByte() }
    controller.recordVideo(ByteBuffer.wrap(first), bufferInfoOf(first.size))
    controller.awaitFrames(1)

    val second = ByteArray(300) { it.toByte() }
    controller.recordVideo(ByteBuffer.wrap(second), bufferInfoOf(second.size))
    controller.awaitFrames(1)
    controller.stopRecord()

    assertEquals(2, controller.written.size)
    //writing the first one recycled its array, so the second must get the very same one
    assertSame(controller.written[0].first, controller.written[1].first)
    //but capped to its own size, the 0xFF left behind are unreachable
    assertEquals(second.size, controller.written[1].second)
  }

  @Test
  fun `GIVEN a frame sent while startRecordImp runs WHEN record THEN the muxer never gets it`() {
    val controller = FakeRecordController()
    controller.latch = CountDownLatch(1)
    controller.onStartRecordImp = {
      //the encoder keeps sending frames while the muxer is still being created
      val early = byteArrayOf(0, 0, 0, 1, 101, 1, 2, 3)
      controller.recordVideo(ByteBuffer.wrap(early), bufferInfoOf(early.size))
      //time enough for the muxer thread to take it if the recorder already accepted frames
      Thread.sleep(200)
    }
    controller.start()

    val frame = byteArrayOf(0, 0, 0, 1, 101, 9, 8, 7)
    controller.recordVideo(ByteBuffer.wrap(frame), bufferInfoOf(frame.size))
    controller.awaitFrames(1)
    controller.stopRecord()

    assertEquals(0, controller.writtenWhileStarting.get())
    assertEquals(1, controller.written.size)
    val (array, capacity) = controller.written[0]
    assertArrayEquals(frame, array.copyOfRange(0, capacity))
  }

  @Test
  fun `GIVEN a frame WHEN record THEN the muxer receives the same bytes`() {
    val controller = FakeRecordController()
    controller.latch = CountDownLatch(1)
    controller.start()

    val frame = byteArrayOf(0, 0, 0, 1, 101, 9, 8, 7)
    controller.recordVideo(ByteBuffer.wrap(frame), bufferInfoOf(frame.size))
    controller.awaitFrames(1)
    controller.stopRecord()

    val (array, capacity) = controller.written[0]
    assertArrayEquals(frame, array.copyOfRange(0, capacity))
  }

  private val sample = byteArrayOf(0, 0, 0, 1, 101, 9, 8, 7)
  private val fileStart = 5_000_000L

  private fun AsyncBaseRecordController.video(timeUs: Long) =
    recordVideo(ByteBuffer.wrap(sample), bufferInfoOf(sample.size, timeUs))

  private fun AsyncBaseRecordController.audio(timeUs: Long) =
    recordAudio(ByteBuffer.wrap(sample), bufferInfoOf(sample.size, timeUs))

  //GPX R78
  @Test
  fun `GIVEN video opens the file WHEN sound stamped earlier arrives THEN it is dropped, not stacked at zero`() {
    val controller = FakeRecordController()
    controller.latch = CountDownLatch(3)
    controller.start()

    controller.video(fileStart)
    //the audio pipeline runs behind the video one
    controller.audio(fileStart - 200_000)
    controller.audio(fileStart - 1)
    controller.audio(fileStart)
    controller.audio(fileStart + 20_000)
    controller.awaitFrames(1)
    controller.stopRecord()

    assertEquals(
      listOf(MediaFrame.Type.VIDEO to 0L, MediaFrame.Type.AUDIO to 0L, MediaFrame.Type.AUDIO to 20_000L),
      controller.times.toList()
    )
  }

  //GPX R78 — only sound is dropped: a file must not lose its keyframe
  @Test
  fun `GIVEN sound opens the file WHEN video stamped earlier arrives THEN it is kept at zero`() {
    val controller = FakeRecordController()
    controller.latch = CountDownLatch(2)
    controller.start()

    controller.audio(fileStart)
    controller.video(fileStart - 1_000)
    controller.awaitFrames(1)
    controller.stopRecord()

    assertEquals(
      listOf(MediaFrame.Type.AUDIO to 0L, MediaFrame.Type.VIDEO to 0L),
      controller.times.toList()
    )
  }

  //GPX R78 — each file has its own start, so a rollover drops against the new file's
  @Test
  fun `GIVEN a second file WHEN sound from before it arrives THEN it is dropped`() {
    val controller = FakeRecordController()
    controller.start()
    controller.video(fileStart)
    controller.awaitFrames(1)
    controller.stopRecord()
    controller.times.clear()

    controller.latch = CountDownLatch(2)
    controller.start()
    controller.video(fileStart + 1_000_000)
    controller.audio(fileStart + 800_000)
    controller.audio(fileStart + 1_010_000)
    controller.awaitFrames(1)
    controller.stopRecord()

    assertEquals(
      listOf(MediaFrame.Type.VIDEO to 0L, MediaFrame.Type.AUDIO to 10_000L),
      controller.times.toList()
    )
  }
}
