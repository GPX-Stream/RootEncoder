package com.pedro.whip

import com.pedro.common.ConnectChecker
import com.pedro.common.VideoCodec
import com.pedro.whip.webrtc.CommandsManager
import org.junit.Test
import org.mockito.kotlin.mock
import java.nio.ByteBuffer

/**
 * GPX R87 — an incomplete parameter set is dropped. It arrives on the codec's callback thread, where a
 * throw ends the process.
 */
class WhipSenderVideoInfoTest {

  private fun set() = ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1, 0x67, 0x42))

  @Test
  fun `an incomplete parameter set does not throw`() {
    val commands = CommandsManager()
    val sender = WhipSender(mock<ConnectChecker>(), commands)
    commands.videoCodec = VideoCodec.H264
    sender.setVideoInfo(set(), null, null)
    commands.videoCodec = VideoCodec.H265
    sender.setVideoInfo(set(), null, set())
    sender.setVideoInfo(set(), set(), null)
  }
}
