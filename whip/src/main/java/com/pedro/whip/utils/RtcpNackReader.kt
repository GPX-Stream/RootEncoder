package com.pedro.whip.utils

import com.pedro.common.TimeUtils
import com.pedro.common.VideoLossReading
import com.pedro.rtsp.utils.CryptoProperties
import com.pedro.rtsp.utils.CryptoUtils
import com.pedro.rtsp.utils.RtpConstants
import java.nio.ByteBuffer
import java.security.MessageDigest

/** The packets of one stream that the server asks to have sent again. */
data class Nack(val mediaSsrc: Long, val sequences: List<Int>)

/**
 * GPX R90 — reads the generic NACKs (RFC 4585 6.2.1) out of the server's SRTCP. A packet that does
 * not authenticate, or that was read before, is not acted on (RFC 3711 3.3.2).
 *
 * GPX R91 — the same pass keeps the newest receiver report's loss for [videoSsrc] ([videoLoss]).
 * One reader serves one connection, so a reading cannot outlive it. [nowMs] is elapsed realtime.
 */
class RtcpNackReader(
  serverRtcp: CryptoProperties,
  private val videoSsrc: Long,
  private val nowMs: () -> Long = { TimeUtils.getCurrentTimeMillis() },
) {

  // GPX R91 — written by the receive loop, read from the app's thread
  @Volatile private var lastReport: Report? = null

  private class Report(val number: Long, val highestSequence: Int, val lossFraction: Float, val atMs: Long)

  private val crypto = CryptoUtils(serverRtcp)

  // per sender: the highest SRTCP index read, and a mask of the 64 at and below it
  private val replay = HashMap<Long, Pair<Int, Long>>()

  fun read(packet: ByteArray): List<Nack> {
    // RTCP rather than RTP (RFC 5761 4)
    if (packet.size < 2 || (packet[1].toInt() and 0xFF) !in 192..223) return emptyList()
    val plain = decrypt(packet) ?: return emptyList()
    val nacks = mutableListOf<Nack>()
    var at = 0
    while (at + 4 <= plain.size) {
      val format = plain[at].toInt() and 0x1F
      val type = plain[at + 1].toInt() and 0xFF
      val end = at + 4 * (u16(plain, at + 2) + 1)
      if (end > plain.size) break
      // GPX R91 — a report block follows the sender's SSRC, and in a sender report 20 more bytes
      if (type == SENDER_REPORT) reportBlocks(plain, at + 28, end, format)
      if (type == RECEIVER_REPORT) reportBlocks(plain, at + 8, end, format)
      if (type == TRANSPORT_FEEDBACK && format == GENERIC_NACK && end - at >= 16) {
        nacks.add(Nack(u32(plain, at + 8), sequences(plain, at + 12, end)))
      }
      at = end
    }
    return nacks
  }

  /** GPX R91 — the newest counted report on the video stream, or null before the first. */
  fun videoLoss(): VideoLossReading? =
    lastReport?.let { VideoLossReading(it.number, it.lossFraction, nowMs() - it.atMs) }

  // GPX R91 — a block counts only when the server has received something newer since the last
  // counted one, or has started its count again, so a link that delivers nothing ages instead of
  // reading as no loss
  private fun reportBlocks(data: ByteArray, from: Int, end: Int, count: Int) {
    var at = from
    repeat(count) {
      if (at + REPORT_BLOCK_SIZE > end) return
      if (u32(data, at) == videoSsrc) {
        val highest = u32(data, at + 8).toInt()
        val last = lastReport
        // the subtraction wraps with the 32-bit extended sequence number. Far behind is a receiver
        // that started its count again (RFC 3550 A.1), not a late report
        val ahead = if (last == null) 1 else highest - last.highestSequence
        if (ahead > 0 || ahead < -RECEIVER_RESTART) {
          val fraction = (data[at + 4].toInt() and 0xFF) / 256f
          lastReport = Report((last?.number ?: 0) + 1, highest, fraction, nowMs())
        }
      }
      at += REPORT_BLOCK_SIZE
    }
  }

  // each entry is a sequence number and a mask of the 16 that follow it
  private fun sequences(data: ByteArray, from: Int, end: Int): List<Int> {
    val sequences = mutableListOf<Int>()
    var at = from
    while (at + 4 <= end) {
      val first = u16(data, at)
      val mask = u16(data, at + 2)
      sequences.add(first)
      for (bit in 0..15) if (mask and (1 shl bit) != 0) sequences.add((first + bit + 1) and 0xFFFF)
      at += 4
    }
    return sequences
  }

  // RFC 3711 3.4: header (8) | encrypted payload | E + index (4) | auth tag
  private fun decrypt(packet: ByteArray): ByteArray? {
    val tagAt = packet.size - RtpConstants.HMAC_SIZE
    val indexAt = tagAt - 4
    if (indexAt < 8) return null
    val tag = crypto.calculateHmac(packet.copyOfRange(0, tagAt))
    if (!MessageDigest.isEqual(tag, packet.copyOfRange(tagAt, packet.size))) return null
    val word = ByteBuffer.wrap(packet, indexAt, 4).int
    if (!isNew(u32(packet, 4), word and 0x7FFFFFFF)) return null
    if (word >= 0) return packet.copyOfRange(0, indexAt) // E bit clear: sent in the clear
    val iv = crypto.generateIv(u32(packet, 4), (word and 0x7FFFFFFF).toLong())
    return packet.copyOfRange(0, 8) + crypto.encrypt(packet.copyOfRange(8, indexAt), iv)
  }

  private fun isNew(sender: Long, index: Int): Boolean {
    val (highest, mask) = replay[sender] ?: run {
      replay[sender] = index to 1L
      return true
    }
    if (index > highest) {
      val shift = index - highest
      replay[sender] = index to (if (shift < REPLAY_WINDOW) (mask shl shift) or 1L else 1L)
      return true
    }
    val behind = highest - index
    if (behind >= REPLAY_WINDOW || mask and (1L shl behind) != 0L) return false
    replay[sender] = highest to (mask or (1L shl behind))
    return true
  }

  private fun u16(data: ByteArray, at: Int): Int =
    ((data[at].toInt() and 0xFF) shl 8) or (data[at + 1].toInt() and 0xFF)

  private fun u32(data: ByteArray, at: Int): Long = ByteBuffer.wrap(data, at, 4).int.toLong() and 0xFFFFFFFFL

  private companion object {
    const val SENDER_REPORT = 200
    const val RECEIVER_REPORT = 201
    const val REPORT_BLOCK_SIZE = 24
    // RFC 3550 A.1 MAX_DROPOUT: a jump this large makes a receiver start its count again
    const val RECEIVER_RESTART = 3_000
    const val TRANSPORT_FEEDBACK = 205
    const val GENERIC_NACK = 1
    const val REPLAY_WINDOW = 64
  }
}
