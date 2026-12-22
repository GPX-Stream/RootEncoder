package com.pedro.whip.utils

/**
 * GPX R90 — the media packets sent last, kept so that one the server asks for again (RTCP NACK) can
 * be written again, byte for byte.
 *
 * A packet is held at its sequence number modulo [capacity], so a newer one replaces the oldest.
 * [maxAgeMs] bounds how late a resend can be. [minGapMs] stops a request that the server repeats
 * from being answered each time it arrives.
 */
class ResendBuffer(
  private val capacity: Int,
  private val maxAgeMs: Long,
  private val minGapMs: Long,
  private val nanoTime: () -> Long,
) {

  private class Entry(val packet: ByteArray, val sentAt: Long, var resentAt: Long? = null)

  private val entries = arrayOfNulls<Entry>(capacity)

  /** [packet] is an RTP or SRTP packet. Its header, with the sequence number, is in the clear. */
  @Synchronized
  fun put(packet: ByteArray) {
    if (packet.size < 4) return
    entries[sequenceOf(packet) % capacity] = Entry(packet, nanoTime())
  }

  /** The packet to write again for [sequence], or null when none should be written. */
  @Synchronized
  fun take(sequence: Int): ByteArray? {
    val entry = entries[sequence % capacity] ?: return null
    if (sequenceOf(entry.packet) != sequence) return null
    val now = nanoTime()
    if (now - entry.sentAt > maxAgeMs * NANOS_PER_MS) return null
    entry.resentAt?.let { if (now - it < minGapMs * NANOS_PER_MS) return null }
    entry.resentAt = now
    return entry.packet
  }

  @Synchronized
  fun clear() = entries.fill(null)

  private fun sequenceOf(packet: ByteArray): Int =
    ((packet[2].toInt() and 0xFF) shl 8) or (packet[3].toInt() and 0xFF)

  private companion object {
    const val NANOS_PER_MS = 1_000_000L
  }
}

/**
 * GPX R90 — caps what resends add to the uplink: 1 byte for every [share] bytes of media sent, saved
 * up to [maxBytes]. On a full uplink, unlimited resends add traffic and deliver nothing more.
 */
class ResendBudget(private val share: Int, private val maxBytes: Int) {
  private var credit = maxBytes

  @Synchronized
  fun onMedia(bytes: Int) {
    credit = minOf(maxBytes, credit + bytes / share)
  }

  /** Returns [bytes] that were reserved and not sent. */
  @Synchronized
  fun giveBack(bytes: Int) {
    credit = minOf(maxBytes, credit + bytes)
  }

  /** Takes [bytes] from the budget, or returns false and takes nothing. */
  @Synchronized
  fun spend(bytes: Int): Boolean {
    if (credit < bytes) return false
    credit -= bytes
    return true
  }
}
