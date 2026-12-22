package com.pedro.whip.utils

import com.pedro.rtsp.utils.CryptoProperties
import com.pedro.rtsp.utils.CryptoUtils
import com.pedro.rtsp.utils.RtpConstants
import java.nio.ByteBuffer

/**
 * GPX diagnostic (gpxstream-app #1529), not for release. Decrypts the server's SRTCP and logs one
 * summary line a second: receiver-report loss and round trip, and the NACK, PLI, FIR, REMB and
 * transport-cc feedback. It reads only; nothing is resent or changed.
 *
 * The round trip is read against the sender report's clock, which is elapsedRealtimeNanos.
 */
class RtcpProbe(
  serverRtcp: CryptoProperties,
  private val videoSsrc: Long,
  private val audioSsrc: Long,
  private val nanoTime: () -> Long,
  private val log: (String) -> Unit,
) {

  private val crypto = CryptoUtils(serverRtcp)
  private var windowStart = nanoTime()
  private var packets = 0
  private var authFail = 0
  private var nackVideo = 0
  private var nackVideoNew = 0
  private var nackAudio = 0
  private var pli = 0
  private var fir = 0
  private var transportCc = 0
  private var remb: Long? = null
  private var videoReport: String? = null
  private var audioReport: String? = null
  private val other = sortedMapOf<String, Int>()
  private val asked = object : LinkedHashMap<Int, Unit>() {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Unit>?) = size > 4096
  }

  /** True for a datagram that is RTCP rather than RTP (RFC 5761 4). */
  fun isRtcp(bytes: ByteArray): Boolean = bytes.size >= 2 && (bytes[1].toInt() and 0xFF) in 192..223

  fun onPacket(bytes: ByteArray) {
    if (!isRtcp(bytes)) return
    packets++
    val plain = decrypt(bytes)
    if (plain == null) authFail++ else parse(plain)
    flushIfDue()
  }

  // RFC 3711 3.4: header (8) | encrypted payload | E + index (4) | auth tag
  private fun decrypt(bytes: ByteArray): ByteArray? {
    val tagAt = bytes.size - RtpConstants.HMAC_SIZE
    val indexAt = tagAt - 4
    if (indexAt < 8) return null
    val tag = crypto.calculateHmac(bytes.copyOfRange(0, tagAt))
    if (!tag.contentEquals(bytes.copyOfRange(tagAt, bytes.size))) return null
    val word = ByteBuffer.wrap(bytes, indexAt, 4).int
    if (word >= 0) return bytes.copyOfRange(0, indexAt) // E bit clear: sent in the clear
    val iv = crypto.generateIv(u32(bytes, 4), (word and 0x7FFFFFFF).toLong())
    val payload = crypto.encrypt(bytes.copyOfRange(8, indexAt), iv)
    return bytes.copyOfRange(0, 8) + payload
  }

  private fun parse(data: ByteArray) {
    var at = 0
    while (at + 4 <= data.size) {
      val count = data[at].toInt() and 0x1F
      val type = data[at + 1].toInt() and 0xFF
      val end = at + 4 * ((((data[at + 2].toInt() and 0xFF) shl 8) or (data[at + 3].toInt() and 0xFF)) + 1)
      if (end > data.size) {
        count("truncated")
        return
      }
      when (type) {
        200 -> reports(data, at + 28, end, count)
        201 -> reports(data, at + 8, end, count)
        205 -> when (count) {
          1 -> nack(data, at, end)
          15 -> transportCc++
          else -> count("$type/$count")
        }
        206 -> when {
          count == 1 -> pli++
          count == 4 -> fir++
          count == 15 && end - at >= 20 && String(data, at + 12, 4) == "REMB" -> {
            val exp = (data[at + 17].toInt() and 0xFF) shr 2
            val mantissa = ((data[at + 17].toInt() and 0x03) shl 16) or
              ((data[at + 18].toInt() and 0xFF) shl 8) or (data[at + 19].toInt() and 0xFF)
            remb = mantissa.toLong() shl exp
          }
          else -> count("$type/$count")
        }
        else -> count("$type")
      }
      at = end
    }
  }

  private fun reports(data: ByteArray, from: Int, end: Int, count: Int) {
    var at = from
    repeat(count) {
      if (at + 24 > end) return
      val ssrc = u32(data, at)
      val fraction = (data[at + 4].toInt() and 0xFF) * 100.0 / 256
      val lost = (u32(data, at + 4) and 0xFFFFFF).let { if (it >= 0x800000) it - 0x1000000 else it }
      val lsr = u32(data, at + 16)
      val dlsr = u32(data, at + 20)
      val rtt = if (lsr == 0L) "?" else {
        val now = nanoTime()
        val compact = ((now / 1_000_000_000L and 0xFFFF) shl 16) or (now % 1_000_000_000L * 65536 / 1_000_000_000L)
        "${((compact - lsr - dlsr) and 0xFFFFFFFFL) * 1000 / 65536}ms"
      }
      val line = "lost=%.1f%% total=%d jitter=%d rtt=%s".format(fraction, lost, u32(data, at + 12), rtt)
      when (ssrc) {
        videoSsrc -> videoReport = line
        audioSsrc -> audioReport = line
        else -> count("report-for-unknown-ssrc")
      }
      at += 24
    }
  }

  private fun nack(data: ByteArray, start: Int, end: Int) {
    if (end - start < 12) return
    val media = u32(data, start + 8)
    var at = start + 12
    while (at + 4 <= end) {
      val first = ((data[at].toInt() and 0xFF) shl 8) or (data[at + 1].toInt() and 0xFF)
      val mask = ((data[at + 2].toInt() and 0xFF) shl 8) or (data[at + 3].toInt() and 0xFF)
      for (bit in -1..15) {
        if (bit >= 0 && mask and (1 shl bit) == 0) continue
        if (media != videoSsrc) {
          nackAudio++
          continue
        }
        nackVideo++
        if (asked.put((first + bit + 1) and 0xFFFF, Unit) == null) nackVideoNew++
      }
      at += 4
    }
  }

  private fun flushIfDue() {
    val now = nanoTime()
    val elapsed = now - windowStart
    if (elapsed < 1_000_000_000L) return
    log(
      "rtcp ${elapsed / 1_000_000}ms: packets=$packets authFail=$authFail | video ${videoReport ?: "no report"} | " +
        "audio ${audioReport ?: "no report"} | nack video=$nackVideo (new $nackVideoNew) audio=$nackAudio | " +
        "pli=$pli fir=$fir transportCc=$transportCc remb=${remb ?: "-"} other=$other",
    )
    windowStart = now
    packets = 0
    authFail = 0
    nackVideo = 0
    nackVideoNew = 0
    nackAudio = 0
    pli = 0
    fir = 0
    transportCc = 0
    remb = null
    videoReport = null
    audioReport = null
    other.clear()
  }

  private fun count(key: String) {
    other[key] = (other[key] ?: 0) + 1
  }

  private fun u32(data: ByteArray, at: Int): Long = ByteBuffer.wrap(data, at, 4).int.toLong() and 0xFFFFFFFFL
}
