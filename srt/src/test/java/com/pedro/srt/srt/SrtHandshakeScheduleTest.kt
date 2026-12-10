package com.pedro.srt.srt

import com.pedro.common.ConnectChecker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * GPX R8, R48 — when [SrtClient]'s own handshake loop sends its knocks, and that the handshake
 * budget reaches the first knock after a capped gap. [HandshakeTimeoutTest] covers the budget
 * arithmetic; this drives the real client against a server that never answers.
 *
 * Time comes from [SrtClient.nowMs] and moves in 250 ms steps. A step is taken only after the loop
 * has read the clock four times at the current value, which is at least one full socket read, so a
 * knock sent at that value has reached the server before the clock moves.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SrtHandshakeScheduleTest {

  private val startMs = 1_000L // not 0: the loop uses 0 for "nothing sent yet"
  private val clockMs = AtomicLong(startMs)
  private val clockReads = AtomicInteger(0)
  private val knocks = CopyOnWriteArrayList<Long>()
  private val failures = CopyOnWriteArrayList<String>()
  private lateinit var server: DatagramSocket
  private lateinit var receiver: Thread

  private val checker = object : ConnectChecker {
    override fun onConnectionStarted(url: String) {}
    override fun onConnectionSuccess() {}
    override fun onConnectionFailed(reason: String) { failures.add(reason) }
    override fun onNewBitrate(bitrate: Long) {}
    override fun onDisconnect() {}
    override fun onAuthError() {}
    override fun onAuthSuccess() {}
  }

  @Before
  fun setUp() {
    Dispatchers.setMain(UnconfinedTestDispatcher())
    server = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
    receiver = thread(isDaemon = true) {
      val buf = ByteArray(2048)
      while (true) {
        try {
          server.receive(DatagramPacket(buf, buf.size))
        } catch (_: Exception) {
          break
        }
        // a handshake is a control packet (top bit set) of control type 0
        if ((buf[0].toInt() and 0xFF) == 0x80 && buf[1].toInt() == 0) knocks.add(clockMs.get() - startMs)
      }
    }
  }

  @After
  fun tearDown() {
    server.close()
    receiver.join(1_000)
    Dispatchers.resetMain()
  }

  private fun waitUntil(what: String, condition: () -> Boolean) {
    val end = System.currentTimeMillis() + 15_000
    while (!condition()) {
      assertTrue("timed out waiting for: $what", System.currentTimeMillis() < end)
      Thread.sleep(10)
    }
  }

  @Test
  fun `an unanswered handshake knocks on a doubling gap and gives up after the first capped one`() {
    val client = SrtClient(checker)
    client.nowMs = {
      clockReads.incrementAndGet()
      clockMs.get()
    }
    val scope = SrtClient::class.java.getDeclaredField("scope").apply { isAccessible = true }
    try {
      client.connect("srt://127.0.0.1:${server.localPort}/test?latency=120")
      while (failures.isEmpty() && clockMs.get() - startMs < 10_000) {
        val readsAtThisStep = clockReads.get()
        waitUntil("the handshake loop to turn or give up") {
          failures.isNotEmpty() || clockReads.get() >= readsAtThisStep + 4
        }
        if (failures.isEmpty()) clockMs.addAndGet(250)
      }

      assertEquals(listOf(0L, 250L, 750L, 1_750L, 3_750L), knocks.toList())
      assertEquals(firstCappedKnockMs(), knocks.last())
      assertEquals(
        listOf("Error configure stream, Poll timed out (no induction response in 4000ms)"),
        failures.toList()
      )
    } finally {
      val before = scope.get(client)
      client.disconnect()
      // the stop calls back on the main dispatcher, so it ends before the dispatcher is reset
      waitUntil("the stop to finish") { scope.get(client) !== before }
    }
  }
}
