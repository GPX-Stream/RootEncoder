package com.pedro.srt.mpeg2ts

import com.pedro.srt.mpeg2ts.psi.PsiManager
import com.pedro.srt.mpeg2ts.service.Mpeg2TsService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * GPX R71 — the stream's reference clock (PCR) and the picture and sound timestamps (PTS) are on one
 * clock: the PCR comes from the frame's own timestamp, on the PCR PID only, and each PTS sits after it.
 */
class Mpeg2TsClockTest {

  private class Stream(video: Boolean) {
    val service = Mpeg2TsService()
    val psiManager: PsiManager
    val audioPid: Int
    val videoPid: Int
    private val packetizers = mutableMapOf<Int, MpegTsPacketizer>()
    val packets = mutableListOf<ByteArray>()

    init {
      service.addTrack(Codec.AAC)
      if (video) service.addTrack(Codec.AVC)
      service.generatePmt()
      psiManager = PsiManager(service)
      audioPid = psiManager.getAudioPid().toInt()
      videoPid = if (video) psiManager.getVideoPid().toInt() else -1
    }

    /** Each track has its own packetizer, as each packet class does. */
    fun write(pid: Int, timestampUs: Long) {
      val isVideo = pid == videoPid
      val pes = Pes(
        pid, true, if (isVideo) PesType.VIDEO else PesType.AUDIO, timestampUs,
        ByteBuffer.wrap(ByteArray(if (isVideo) 900 else 100) { 0x55 })
      )
      packets += packetizers.getOrPut(pid) { MpegTsPacketizer(psiManager) }.write(listOf(pes))
    }

    fun video(timestampUs: Long) = write(videoPid, timestampUs)
    fun audio(timestampUs: Long) = write(audioPid, timestampUs)
  }

  /**
   * Pictures every 33 ms from 5 s. Sound is written 650 ms behind the picture with the same time in
   * the first half, and 250 ms ahead of it in the second.
   */
  private fun mixedStream(): Stream {
    val s = Stream(video = true)
    val order = mutableListOf<Pair<Long, Pair<Boolean, Long>>>()
    for (i in 0 until 120) {
      val t = START_US + i * FRAME_US
      val audioLagUs = if (i < 60) 650_000L else -250_000L
      order += t to (true to t)
      order += (t + audioLagUs) to (false to t)
    }
    order.sortedBy { it.first }.forEach { (_, frame) ->
      if (frame.first) s.video(frame.second) else s.audio(frame.second)
    }
    return s
  }

  @Test
  fun `every PCR is on the PCR PID that the PMT names`() {
    val s = mixedStream()
    val pids = s.packets.filter { pcrUs(it) != null }.map { pidOf(it) }.toSet()

    assertEquals(setOf(s.videoPid), pids)
    assertEquals(s.service.pcrPid!!.toInt(), s.videoPid)
  }

  @Test
  fun `every PTS is at or after the last PCR before it and less than one second after`() {
    val s = mixedStream()
    val pcrPid = s.service.pcrPid!!.toInt()
    var lastPcrUs: Long? = null
    var checked = 0
    val outside = mutableListOf<Long>()
    for (packet in s.packets) {
      if (pidOf(packet) == pcrPid) pcrUs(packet)?.let { lastPcrUs = it }
      val pts = ptsUs(packet) ?: continue
      // sound written before the first picture has no clock yet
      val pcr = lastPcrUs ?: continue
      val ahead = pts - pcr
      checked++
      if (ahead < 0 || ahead >= 1_000_000) outside += ahead
    }
    assertTrue("checked $checked", checked > 150)
    assertTrue("PTS minus PCR out of range: ${outside.take(5)} (${outside.size})", outside.isEmpty())
  }

  @Test
  fun `the PCR never goes backwards, also for a frame stamped below the one before`() {
    val s = Stream(video = true)
    listOf(5_000_000L, 5_033_000L, 5_010_000L, 5_066_000L).forEach { s.video(it) }

    val pcrs = s.packets.mapNotNull { pcrUs(it) }
    assertEquals(4, pcrs.size)
    listOf(5_000_000L, 5_033_000L, 5_033_000L, 5_066_000L).zip(pcrs).forEach { (e, a) -> assertNear(e, a) }
  }

  @Test
  fun `a reset forgets the last PCR`() {
    val s = Stream(video = true)
    val packetizer = MpegTsPacketizer(s.psiManager)
    fun write(t: Long) = packetizer.write(
      listOf(Pes(s.videoPid, true, PesType.VIDEO, t, ByteBuffer.wrap(ByteArray(100))))
    ).mapNotNull { pcrUs(it) }.single()

    write(60_000_000)
    packetizer.reset()

    assertNear(1_000_000, write(1_000_000))
  }

  @Test
  fun `the PCR is the frame's own timestamp and its PTS is the lead after it`() {
    val s = Stream(video = true)
    s.video(START_US)

    val first = s.packets.first()
    assertNear(START_US, pcrUs(first)!!)
    assertNear(START_US + LEAD_US, ptsUs(first)!!)
  }

  @Test
  fun `in an audio-only stream the PCR is on the audio PID`() {
    val s = Stream(video = false)
    s.audio(START_US)
    s.audio(START_US + 21_333)

    val pcrs = s.packets.mapNotNull { p -> pcrUs(p)?.let { pidOf(p) to it } }
    assertEquals(listOf(s.audioPid, s.audioPid), pcrs.map { it.first })
    assertNear(START_US, pcrs.first().second)
  }

  private fun assertNear(expectedUs: Long, actualUs: Long) =
    assertTrue("expected $expectedUs us, got $actualUs us", kotlin.math.abs(expectedUs - actualUs) <= 12)

  companion object {
    const val START_US = 5_000_000L
    const val FRAME_US = 33_333L

    /** The presentation lead, written out here so the test states the number itself. */
    const val LEAD_US = 700_000L

    fun pidOf(p: ByteArray): Int = ((p[1].toInt() and 0x1F) shl 8) or (p[2].toInt() and 0xFF)

    private fun hasAdaptation(p: ByteArray) = (p[3].toInt() and 0x20) != 0

    /** The PCR of a TS packet in microseconds, or null when it carries none. */
    fun pcrUs(p: ByteArray): Long? {
      if (!hasAdaptation(p) || (p[4].toInt() and 0xFF) == 0 || (p[5].toInt() and 0x10) == 0) return null
      fun b(i: Int) = p[i].toLong() and 0xFF
      val base = (b(6) shl 25) or (b(7) shl 17) or (b(8) shl 9) or (b(9) shl 1) or (b(10) shr 7)
      val ext = ((b(10) and 1) shl 8) or b(11)
      return (base * 300 + ext) / 27
    }

    /** The PTS of the PES header that starts in a TS packet in microseconds, or null when none starts. */
    fun ptsUs(p: ByteArray): Long? {
      if ((p[1].toInt() and 0x40) == 0 || (p[3].toInt() and 0x10) == 0) return null
      val at = if (hasAdaptation(p)) 5 + (p[4].toInt() and 0xFF) else 4
      if (at + 14 > p.size || p[at].toInt() != 0 || p[at + 1].toInt() != 0 || p[at + 2].toInt() != 1) return null
      fun b(i: Int) = p[at + 9 + i].toLong() and 0xFF
      val ticks = (((b(0) shr 1) and 0x7) shl 30) or (b(1) shl 22) or ((b(2) shr 1) shl 15) or
        (b(3) shl 7) or (b(4) shr 1)
      return ticks * 100 / 9
    }
  }
}
