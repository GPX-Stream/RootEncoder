package com.pedro.whip

import com.pedro.rtsp.utils.CryptoUtils
import com.pedro.whip.dtls.DtlsUtils
import com.pedro.whip.utils.Nack
import com.pedro.whip.utils.ResendBuffer
import com.pedro.whip.utils.RtcpNackReader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer

// GPX R90
class ResendTest {

  private var now = 0L
  private val buffer = ResendBuffer(capacity = 4, maxAgeMs = 1_000, minGapMs = 100, nanoTime = { now })

  private fun rtp(sequence: Int) = byteArrayOf(0x80.toByte(), 96, (sequence shr 8).toByte(), sequence.toByte(), 1, 2)

  private fun atMs(ms: Long) { now = ms * 1_000_000 }

  @Test
  fun `a held packet is given back byte for byte`() {
    buffer.put(rtp(65_535))
    assertArrayEquals(rtp(65_535), buffer.take(65_535))
  }

  @Test
  fun `a packet that a newer one replaced, or that was never sent, is not given`() {
    buffer.put(rtp(1))
    buffer.put(rtp(5))
    assertNull(buffer.take(1))
    assertNull(buffer.take(2))
  }

  @Test
  fun `a repeated request is answered once per gap, and not after the age limit`() {
    buffer.put(rtp(7))
    atMs(10)
    assertArrayEquals(rtp(7), buffer.take(7))
    atMs(109)
    assertNull(buffer.take(7))
    atMs(110)
    assertArrayEquals(rtp(7), buffer.take(7))
    atMs(1_001)
    assertNull(buffer.take(7))
  }

  private val exported = ByteArray(60) { it.toByte() }
  private val serverSends = DtlsUtils.deriveSrtpKeys(exported, isClient = false).rtcp
  private val reader = RtcpNackReader(DtlsUtils.deriveSrtpKeys(exported, isClient = true).serverRtcp)

  private fun protect(plain: ByteArray): ByteArray {
    val crypto = CryptoUtils(serverSends)
    val ssrc = ByteBuffer.wrap(plain, 4, 4).int.toLong() and 0xFFFFFFFFL
    val body = crypto.encrypt(plain.copyOfRange(8, plain.size), crypto.generateIv(ssrc, 3))
    val packet = plain.copyOfRange(0, 8) + body + ByteBuffer.allocate(4).putInt(3 or (1 shl 31)).array()
    return packet + crypto.calculateHmac(packet)
  }

  private fun rtcp(count: Int, type: Int, vararg words: Long): ByteArray {
    val bytes = ByteBuffer.allocate(4 + words.size * 4)
    bytes.put((0x80 or count).toByte()).put(type.toByte()).putShort(words.size.toShort())
    words.forEach { bytes.putInt(it.toInt()) }
    return bytes.array()
  }

  // an empty receiver report, then a NACK for 65535, 0 and 2 of stream 111
  private val compound = rtcp(0, 201, 9) + rtcp(1, 205, 9, 111, (65_535L shl 16) or 0b101)

  @Test
  fun `a nack in an encrypted compound packet is read, across the sequence wrap`() {
    assertEquals(listOf(Nack(111, listOf(65_535, 0, 2))), reader.read(protect(compound)))
  }

  @Test
  fun `a tampered or cut packet asks for nothing`() {
    val tampered = protect(compound).also { it[10] = (it[10].toInt() xor 1).toByte() }
    assertEquals(emptyList<Nack>(), reader.read(tampered))
    assertEquals(emptyList<Nack>(), reader.read(protect(compound).copyOf(12)))
    assertEquals(emptyList<Nack>(), reader.read(byteArrayOf(0x80.toByte())))
  }
}
