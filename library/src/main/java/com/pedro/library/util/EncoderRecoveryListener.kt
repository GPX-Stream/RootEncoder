package com.pedro.library.util

/** GPX R69 — which of the three encoders a recovery was for. */
enum class RecoveredEncoder { STREAM_VIDEO, RECORD_VIDEO, AUDIO }

/** GPX R69 — how a recovery ended. In the last two the encoder is left stopped. */
enum class EncoderRecoveryOutcome { RESTARTED, RESTART_FAILED, GAVE_UP }

/**
 * GPX R69 — one finished recovery.
 *
 * @property cause what the encoder faulted with.
 * @property restartFailure what the restart threw. Null unless [outcome] is
 * [EncoderRecoveryOutcome.RESTART_FAILED], and null there too when the restart answered false.
 */
data class EncoderRecoveryReport(
  val encoder: RecoveredEncoder,
  val outcome: EncoderRecoveryOutcome,
  val cause: Throwable,
  val restartFailure: Throwable? = null,
)

/** GPX R69 — see StreamBase.setEncoderRecoveryListener. */
fun interface EncoderRecoveryListener {
  fun onEncoderRecovery(report: EncoderRecoveryReport)
}
