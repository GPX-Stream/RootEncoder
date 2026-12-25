/*
 * GPX R92 — what getInboundSilenceMs() answers, for each client that has it.
 */
package com.pedro.common.race

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/**
 * GPX R42, R60 — the one contract of the inbound-silence reading, for the clients that have one (SRT, WHIP;
 * RTMP has none): -1 until a session is established, grows while the peer sends nothing, starts again with a
 * new connect. What a retry's backoff reads differs and each client states its own.
 */
abstract class InboundSilenceContract<C : Any> : ConnectStopRaceContract<C>() {

  protected abstract fun silence(client: C): Long

  /** Points the client's silence clock at [now]. */
  protected abstract fun useClock(client: C, now: () -> Long)

  /** Whether a retry's backoff still answers a number from the old session, and not -1. */
  protected abstract val backoffKeepsAReading: Boolean

  private val offsetMs = AtomicLong(0)

  private companion object {
    const val QUIET_MS = 500L
  }

  private fun clocked(checker: GatedChecker): C = client(checker).also { c ->
    useClock(c) { System.nanoTime() / 1_000_000 + offsetMs.get() }
  }

  private fun established(client: C) {
    connect(client, url)
    waitUntil("sender running") { running(client) }
    // half a second of quiet: a packet still queued from the handshake would stamp the reading again
    waitUntil("a reading that grows") { silence(client) >= QUIET_MS }
  }

  private fun stopAndWait(client: C) {
    val before = field(client, "scope")
    stop(client)
    waitUntil("stop finished") { field(client, "scope") !== before }
  }

  @Test
  fun `silence is unknown until a session is established`() {
    val checker = GatedChecker() // holds the connect inside onConnectionSuccess
    val client = clocked(checker)
    try {
      assertEquals(-1L, silence(client))
      val atStart = AtomicLong(Long.MIN_VALUE)
      checker.onStartedHook = { atStart.set(silence(client)) }
      connect(client, url)
      waitUntil("onConnectionSuccess entered") { checker.successEntered.count == 0L }
      assertEquals("unknown while the connect starts", -1L, atStart.get())
      assertEquals("unknown until the session is established", -1L, silence(client))
      checker.releaseSuccess.countDown()
      waitUntil("a reading") { silence(client) >= 0 }
    } finally {
      checker.releaseSuccess.countDown()
      stopAndWait(client)
      stopLeakedSender(client)
    }
  }

  @Test
  fun `a failed connect leaves silence unknown`() {
    val checker = GatedChecker().apply { releaseSuccess.countDown() }
    val client = clocked(checker)
    try {
      connect(client, unreachableUrl)
      waitUntil("connect error reported") { checker.failures.isNotEmpty() }
      assertEquals(-1L, silence(client))
    } finally {
      stopAndWait(client)
    }
  }

  @Test
  fun `silence grows once the session is established`() {
    val client = clocked(GatedChecker().apply { releaseSuccess.countDown() })
    try {
      established(client)
      offsetMs.addAndGet(6_000)
      assertTrue("${silence(client)}", silence(client) >= 6_000)
    } finally {
      stopAndWait(client)
      stopLeakedSender(client)
    }
  }

  @Test
  fun `a retry backoff reads what this client reads today`() {
    val client = clocked(GatedChecker().apply { releaseSuccess.countDown() })
    try {
      established(client)
      offsetMs.addAndGet(6_000)
      val before = field(client, "scope")
      reconnect(client, 5_000)
      waitUntil("the retry's teardown ended") { field(client, "scope") !== before }
      val read = silence(client)
      if (backoffKeepsAReading) assertTrue("$read", read >= 0) else assertEquals(-1L, read)
    } finally {
      stopAndWait(client)
      stopLeakedSender(client)
    }
  }

  @Test
  fun `a new connect starts the silence again`() {
    val checker = GatedChecker().apply { releaseSuccess.countDown() }
    val client = clocked(checker)
    try {
      established(client)
      offsetMs.addAndGet(30_000)
      stopAndWait(client)
      assertEquals(-1L, silence(client))
      val atStart = AtomicLong(Long.MIN_VALUE)
      checker.onStartedHook = { atStart.set(silence(client)) }
      established(client)
      assertEquals("the new connect does not carry the old reading", -1L, atStart.get())
      assertTrue("${silence(client)}", silence(client) < 30_000)
    } finally {
      stopAndWait(client)
      stopLeakedSender(client)
    }
  }
}
