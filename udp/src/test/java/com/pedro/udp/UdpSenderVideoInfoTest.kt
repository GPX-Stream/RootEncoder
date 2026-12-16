package com.pedro.udp

import com.pedro.common.ConnectChecker
import com.pedro.common.VideoCodec
import org.junit.Test
import org.mockito.kotlin.mock
import java.nio.ByteBuffer

/**
 * GPX R87 — an incomplete parameter set is dropped. It arrives on the codec's callback thread, where a
 * throw ends the process.
 */
class UdpSenderVideoInfoTest {

  private fun set() = ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1, 0x67, 0x42))

  @Test
  fun `an incomplete parameter set does not throw`() {
    val commands = CommandManager()
    val sender = UdpSender(mock<ConnectChecker>(), commands)
    commands.videoCodec = VideoCodec.H264
    sender.setVideoInfo(set(), null, null)
    commands.videoCodec = VideoCodec.H265
    sender.setVideoInfo(set(), null, set())
    sender.setVideoInfo(set(), set(), null)
  }
}
