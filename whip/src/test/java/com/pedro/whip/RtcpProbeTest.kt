package com.pedro.whip

import com.pedro.rtsp.utils.CryptoUtils
import com.pedro.whip.dtls.DtlsUtils
import com.pedro.whip.utils.RtcpProbe
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

// GPX diagnostic (#1529)
class RtcpProbeTest {

  private val exported = ByteArray(60) { it.toByte() }
  // What the server protects with is what a DTLS server derives as its own sending keys
  private val serverSends = DtlsUtils.deriveSrtpKeys(exported, isClient = false).rtcp
  private val weRead = DtlsUtils.deriveSrtpKeys(exported, isClient = true).serverRtcp

  private var now = 100_000_000_000L
  private val lines = mutableListOf<String>()
  private val probe = RtcpProbe(weRead, videoSsrc = 111, audioSsrc = 222, nanoTime = { now }, log = { lines.add(it) })

  private fun protect(plain: ByteArray, index: Int): ByteArray {
    val crypto = CryptoUtils(serverSends)
    val ssrc = ByteBuffer.wrap(plain, 4, 4).int.toLong() and 0xFFFFFFFFL
    val body = crypto.encrypt(plain.copyOfRange(8, plain.size), crypto.generateIv(ssrc, index.toLong()))
    val packet = plain.copyOfRange(0, 8) + body + ByteBuffer.allocate(4).putInt(index or (1 shl 31)).array()
    return packet + crypto.calculateHmac(packet)
  }

  private fun rtcp(count: Int, type: Int, vararg words: Long): ByteArray {
    val buffer = ByteBuffer.allocate(4 + words.size * 4)
    buffer.put((0x80 or count).toByte()).put(type.toByte()).putShort(words.size.toShort())
    words.forEach { buffer.putInt(it.toInt()) }
    return buffer.array()
  }

  @Test
  fun `a report, a nack and a pli are read from one encrypted compound packet`() {
    // sender report time 99.0 s, held 0.5 s by the server, read at 100.0 s plus the flush second
    val lsr = 99L shl 16
    val report = rtcp(1, 201, 9, 111, (64L shl 24) or 7, 1000, 90, lsr, 32768)
    // asks for 500, 501 and 503
    val nack = rtcp(1, 205, 9, 111, (500L shl 16) or 0b101)
    val pli = rtcp(1, 206, 9, 111)
    now = 101_000_000_000L
    probe.onPacket(protect(report + nack + pli, 1))

    val line = lines.single()
    assertTrue(line, "authFail=0" in line)
    assertTrue(line, "video lost=25.0% total=7 jitter=90 rtt=1500ms" in line)
    assertTrue(line, "nack video=3 (new 3) audio=0" in line)
    assertTrue(line, "pli=1" in line)
  }

  @Test
  fun `a tampered packet is counted and not parsed`() {
    val packet = protect(rtcp(1, 206, 9, 111), 2)
    packet[9] = (packet[9].toInt() xor 1).toByte()
    now = 101_000_000_000L
    probe.onPacket(packet)

    assertTrue(lines.single(), "authFail=1" in lines.single() && "pli=0" in lines.single())
  }
}
