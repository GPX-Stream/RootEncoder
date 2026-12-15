package com.pedro.library.base

/**
 * GPX R83 — a start was asked of a [StreamBase] that was released and has not been prepared again.
 * Thrown before the start changed anything, so a caller can tell this refusal from a start that
 * failed part-way.
 */
class StreamReleasedException(message: String) : IllegalStateException(message)
