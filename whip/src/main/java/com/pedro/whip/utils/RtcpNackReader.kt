package com.pedro.whip.utils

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
 */
class RtcpNackReader(serverRtcp: CryptoProperties) {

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
      if (type == TRANSPORT_FEEDBACK && format == GENERIC_NACK && end - at >= 16) {
        nacks.add(Nack(u32(plain, at + 8), sequences(plain, at + 12, end)))
      }
      at = end
    }
    return nacks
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
    const val TRANSPORT_FEEDBACK = 205
    const val GENERIC_NACK = 1
    const val REPLAY_WINDOW = 64
  }
}
