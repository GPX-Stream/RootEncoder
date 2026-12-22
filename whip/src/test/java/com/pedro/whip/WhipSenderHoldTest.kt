package com.pedro.whip

import com.pedro.common.ConnectChecker
import com.pedro.common.frame.MediaFrame
import com.pedro.common.socket.base.UdpPacket
import com.pedro.common.socket.base.UdpStreamSocket
import com.pedro.rtsp.utils.RtpConstants
import com.pedro.whip.webrtc.CommandsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import com.pedro.whip.utils.Nack
import org.junit.Assert.assertArrayEquals
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.mock
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList

/**
 * GPX R72 — what a WHIP sender writes first: the parameter sets and the keyframe, then sound. The
 * sender has no SRTP keys here, so the packets it writes can be read.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WhipSenderHoldTest {

  private class RecordingSocket : UdpStreamSocket() {
    val written = CopyOnWriteArrayList<ByteArray>()

    override suspend fun write(bytes: ByteArray) {
      written.add(bytes.copyOf())
    }

    override suspend fun write(bytes: ByteArray, host: String, port: Int) = write(bytes)
    override suspend fun close() {}
    override suspend fun bind() {}
    override suspend fun read(): ByteArray = ByteArray(0)
    override suspend fun readPacket(): UdpPacket = throw UnsupportedOperationException()
    override suspend fun setRemoteAddress(host: String, port: Int) {}
    override suspend fun getLocalHost(): String = "127.0.0.1"
    override suspend fun getLocalPort(): Int = 0
    override suspend fun connect() {}
    override fun isConnected(): Boolean = true
    override fun isReachable(): Boolean = true

    // a sender report shares the socket; its second byte is the RTCP packet type
    fun mediaPackets(): List<ByteArray> =
      written.filter { (it[1].toInt() and 0xFF) != RTCP_SENDER_REPORT }
  }

  private val checker: ConnectChecker = mock()

  @Before
  fun setUp() {
    Dispatchers.setMain(UnconfinedTestDispatcher())
  }

  @After
  fun tearDown() {
    Dispatchers.resetMain()
  }

  // GPX R90
  @Test
  fun `a nacked packet is written again unchanged, and one of another stream is not`() = runBlocking {
    val socket = RecordingSocket()
    val commands = CommandsManager().apply { videoDisabled = true }
    val sender = WhipSender(checker, commands)
    sender.setAudioInfo(48_000, true)
    sender.setSocketsInfo(socket)
    sender.start()
    sender.audio(timestampUs = 10_000, mark = 1)
    withTimeout(5_000) { while (socket.mediaPackets().isEmpty()) delay(10) }
    val first = socket.mediaPackets().single()
    val sequence = ((first[2].toInt() and 0xFF) shl 8) or (first[3].toInt() and 0xFF)

    sender.resend(Nack(commands.audioSsrc + 1, listOf(sequence)))
    // requests for a packet that is not held must not use up the resend budget
    sender.resend(Nack(commands.audioSsrc, List(200) { (sequence + 1) and 0xFFFF }))
    sender.resend(Nack(commands.audioSsrc, listOf(sequence)))
    sender.stop()

    assertEquals(2, socket.mediaPackets().size)
    assertArrayEquals(first, socket.mediaPackets()[1])
  }

  @Test
  fun `the first packets are SPS, PPS and the keyframe, and no sound goes ahead of them`() = runBlocking {
    val socket = RecordingSocket()
    val commands = CommandsManager()
    val sender = WhipSender(checker, commands)
    sender.setAudioInfo(48_000, true)
    sender.setVideoInfo(
      ByteBuffer.wrap(annexB(SPS, 0x42, 0x00, 0x1F)),
      ByteBuffer.wrap(annexB(PPS, 0xCE, 0x3C, 0x80)),
      null
    )
    sender.setSocketsInfo(socket)
    sender.start()

    sender.audio(timestampUs = 10_000, mark = 1)
    sender.video(timestampUs = 20_000, header = DELTA_SLICE, isKeyFrame = false)
    sender.audio(timestampUs = 30_000, mark = 2)
    sender.video(timestampUs = 40_000, header = IDR_SLICE, isKeyFrame = true)
    // stamped before the keyframe, though it arrives after it
    sender.audio(timestampUs = 35_000, mark = 3)
    sender.audio(timestampUs = 41_000, mark = 4)

    // the last frame fed is the last the queue hands over, so nothing can follow it
    withTimeout(5_000) {
      while (socket.mediaPackets().none { it.isAudio(commands) && it.firstPayloadByte() == 4 }) delay(10)
    }
    val sent = socket.mediaPackets().map {
      val kind = if (it.isAudio(commands)) "audio" else "video"
      kind to it.firstPayloadByte()
    }
    sender.stop()

    assertEquals(
      listOf("video" to SPS, "video" to PPS, "video" to IDR_SLICE, "audio" to 4),
      sent
    )
  }

  private fun WhipSender.video(timestampUs: Long, header: Int, isKeyFrame: Boolean) {
    val frame = annexB(header, 1, 2, 3, 4)
    val info = MediaFrame.Info(0, frame.size, timestampUs, isKeyFrame)
    sendMediaFrame(ByteBuffer.wrap(frame), info, MediaFrame.Type.VIDEO)
  }

  private fun WhipSender.audio(timestampUs: Long, mark: Int) {
    val frame = byteArrayOf(mark.toByte(), 5, 6, 7)
    val info = MediaFrame.Info(0, frame.size, timestampUs, false)
    sendMediaFrame(ByteBuffer.wrap(frame), info, MediaFrame.Type.AUDIO)
  }

  private fun annexB(vararg nal: Int): ByteArray =
    byteArrayOf(0, 0, 0, 1) + ByteArray(nal.size) { nal[it].toByte() }

  private fun ByteArray.isAudio(commands: CommandsManager): Boolean {
    val payloadType = this[1].toInt() and 0x7F
    return payloadType == RtpConstants.payloadType + commands.rtpTracks.trackAudio
  }

  // for a video packet this is the NAL header: each frame here fits in one packet
  private fun ByteArray.firstPayloadByte(): Int =
    this[RtpConstants.RTP_HEADER_LENGTH].toInt() and 0xFF

  private companion object {
    const val RTCP_SENDER_REPORT = 200
    const val SPS = 0x67
    const val PPS = 0x68
    const val IDR_SLICE = 0x65
    const val DELTA_SLICE = 0x41
  }
}
