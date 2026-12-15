package com.pedro.library.base

/**
 * GPX R83 — a start was asked of a [StreamBase] that was released and has not been prepared again.
 * Thrown at the start's entry, nothing has changed. Thrown from the source start, because a release
 * began while the start ran, the start has undone what it did: the transport or the recording
 * controller is stopped, and a file the controller opened can remain.
 */
class StreamReleasedException(message: String) : IllegalStateException(message)
