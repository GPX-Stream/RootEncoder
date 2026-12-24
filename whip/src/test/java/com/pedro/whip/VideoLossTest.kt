package com.pedro.whip

import com.pedro.common.VideoLossReading
import com.pedro.rtsp.utils.CryptoUtils
import com.pedro.whip.dtls.DtlsUtils
import com.pedro.whip.utils.Nack
import com.pedro.whip.utils.RtcpNackReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer

// GPX R91
class VideoLossTest {

  private var now = 1_000L
  private val exported = ByteArray(60) { it.toByte() }
  private val serverSends = DtlsUtils.deriveSrtpKeys(exported, isClient = false).rtcp
  private val reader = RtcpNackReader(DtlsUtils.deriveSrtpKeys(exported, isClient = true).serverRtcp, VIDEO, { now })
  private var index = 0

  private fun protect(plain: ByteArray): ByteArray {
    val crypto = CryptoUtils(serverSends)
    val ssrc = ByteBuffer.wrap(plain, 4, 4).int.toLong() and 0xFFFFFFFFL
    val at = ++index
    val body = crypto.encrypt(plain.copyOfRange(8, plain.size), crypto.generateIv(ssrc, at.toLong()))
    val packet = plain.copyOfRange(0, 8) + body + ByteBuffer.allocate(4).putInt(at or (1 shl 31)).array()
    return packet + crypto.calculateHmac(packet)
  }

  private fun rtcp(count: Int, type: Int, vararg words: Long): ByteArray {
    val bytes = ByteBuffer.allocate(4 + words.size * 4)
    bytes.put((0x80 or count).toByte()).put(type.toByte()).putShort(words.size.toShort())
    words.forEach { bytes.putInt(it.toInt()) }
    return bytes.array()
  }

  // SSRC, fraction lost in the top byte of the loss word, highest sequence, jitter, LSR, DLSR
  private fun block(ssrc: Long, fraction: Int, highest: Long) =
    longArrayOf(ssrc, (fraction.toLong() shl 24) or 5, highest, 0, 0, 0)

  private fun receiverReport(vararg blocks: LongArray) =
    rtcp(blocks.size, 201, 9, *blocks.fold(longArrayOf()) { all, b -> all + b })

  private fun feed(packet: ByteArray) = reader.read(protect(packet))

  @Test
  fun `there is no reading before the first report`() {
    assertNull(reader.videoLoss())
  }

  @Test
  fun `the video block's loss is read with its age, and the audio block is not`() {
    feed(receiverReport(block(AUDIO, 255, 10), block(VIDEO, 64, 100)))
    now += 250
    assertEquals(VideoLossReading(1, 0.25f, 250), reader.videoLoss())
  }

  @Test
  fun `a report that shows nothing newer received does not count, and the reading ages`() {
    feed(receiverReport(block(VIDEO, 128, 100)))
    now += 3_000
    feed(receiverReport(block(VIDEO, 0, 100)))
    feed(receiverReport(block(VIDEO, 0, 99)))
    assertEquals(VideoLossReading(1, 0.5f, 3_000), reader.videoLoss())
    feed(receiverReport(block(VIDEO, 0, 101)))
    assertEquals(VideoLossReading(2, 0f, 0), reader.videoLoss())
  }

  @Test
  fun `the highest sequence number may wrap`() {
    feed(receiverReport(block(VIDEO, 0, 0xFFFF_FFF0L)))
    feed(receiverReport(block(VIDEO, 64, 3)))
    assertEquals(2L, reader.videoLoss()?.report)
  }

  @Test
  fun `a receiver that started its count again is followed`() {
    feed(receiverReport(block(VIDEO, 0, 0x000C_1000L)))
    feed(receiverReport(block(VIDEO, 64, 0x0000_1C00L)))
    assertEquals(2L, reader.videoLoss()?.report)
  }

  @Test
  fun `a sender report carries its block after the sender information`() {
    feed(rtcp(1, 200, 9, 0, 0, 0, 0, 0, *block(VIDEO, 64, 100)))
    assertEquals(0.25f, reader.videoLoss()?.lossFraction)
  }

  @Test
  fun `a count larger than the packet holds is not read past it, and a later nack still is`() {
    val short = rtcp(4, 201, 9, *block(AUDIO, 0, 1))
    val nack = rtcp(1, 205, 9, AUDIO, 7L shl 16)
    assertEquals(listOf(Nack(AUDIO, listOf(7))), feed(short + nack))
    assertNull(reader.videoLoss())
  }

  private companion object {
    const val VIDEO = 0x9000_0001L
    const val AUDIO = 222L
  }
}
