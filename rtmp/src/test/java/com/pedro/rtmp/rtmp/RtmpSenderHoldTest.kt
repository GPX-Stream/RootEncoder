package com.pedro.rtmp.rtmp

import com.pedro.common.ConnectChecker
import com.pedro.common.frame.MediaFrame
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.mock
import java.nio.ByteBuffer

/**
 * GPX R72 — an RTMP packetizer with no parameter sets throws video away, so a keyframe it cannot send
 * must not end the hold at sender start.
 */
class RtmpSenderHoldTest {

  private fun RtmpSender.video(timestamp: Long, isKeyFrame: Boolean) {
    val data = ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1, 0x65).plus(ByteArray(64) { 0x11 }))
    sendMediaFrame(data, MediaFrame.Info(0, data.remaining(), timestamp, isKeyFrame), MediaFrame.Type.VIDEO)
  }

  @Test
  fun `without parameter sets the hold stays armed until a keyframe that can be sent`() = runBlocking {
    val sender = RtmpSender(mock<ConnectChecker>(), CommandsManagerImp())
    sender.start()
    try {
      sender.video(1, isKeyFrame = true)
      sender.video(2, isKeyFrame = false)
      assertEquals(0, sender.getItemsInCache())

      val sps = ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1, 103, 100, 0, 30, -84, -76, 15, 2, -115, 53, 2, 2, 2, 7, -117, 23, 8))
      val pps = ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1, 104, -18, 13, -117))
      sender.setVideoInfo(sps, pps, null)
      sender.video(3, isKeyFrame = false)
      Thread.sleep(200) // the send loop is running: let it take anything that was queued
      assertEquals(0L, sender.getSentVideoFrames())

      sender.video(4, isKeyFrame = true)
      val end = System.currentTimeMillis() + 2_000
      while (sender.getSentVideoFrames() < 2L && System.currentTimeMillis() < end) Thread.sleep(10)
      Thread.sleep(200)
      // the sequence header and the keyframe
      assertEquals(2L, sender.getSentVideoFrames())
    } finally {
      sender.stop()
    }
  }
}
