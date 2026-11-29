package com.pedro.encoder

import android.media.MediaCodec

/**
 * GPX R69 — who restarts an encoder that faulted. With an owner set
 * ([BaseEncoder.setRecoveryOwner]) the encoder does not restart or stop itself on its codec thread:
 * it hands the fault over and returns. The owner checks [BaseEncoder.isCurrentFault], then
 * [BaseEncoder.allowRestart], and calls [BaseEncoder.endRecovery] on every outcome, a skip included.
 */
fun interface EncoderRecoveryOwner {
  /** Called on the codec's own thread. Must return without blocking on a stop or start. */
  fun onEncoderFault(encoder: BaseEncoder, fault: EncoderFault)
}

/**
 * GPX R69 — one fault of one codec.
 *
 * @property codec the codec that faulted; null for G711, which has none.
 * @property runCount how many times the encoder had been stopped when it faulted.
 * @property restartAllowed false when the [CodecErrorCallback] declined a restart.
 */
class EncoderFault(
  val codec: MediaCodec?,
  val runCount: Long,
  val cause: IllegalStateException,
) {
  @Volatile
  var restartAllowed: Boolean = true
}
