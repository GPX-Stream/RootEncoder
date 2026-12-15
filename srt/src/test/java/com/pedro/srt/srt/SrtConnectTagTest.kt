package com.pedro.srt.srt

import com.pedro.common.ConnectChecker
import com.pedro.common.base.BaseSender
import com.pedro.common.base.ConnectTag
import com.pedro.srt.srt.packets.control.handshake.Handshake
import com.pedro.srt.srt.packets.control.handshake.HandshakeType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * GPX R81 — each connect answer carries the tag of the connect it is for ([ConnectTag]), driven
 * through the real [SrtClient] against a loopback server that completes the handshake.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SrtConnectTagTest {

  private class LoopbackServer {
    val socket = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
    private val running = AtomicBoolean(true)
    private val worker = thread(isDaemon = true) {
      val buf = ByteArray(2048)
      while (running.get()) {
        val packet = DatagramPacket(buf, buf.size)
        try {
          socket.receive(packet)
        } catch (_: Exception) {
          break
        }
        if ((buf[0].toInt() and 0xFF) == 0x80 && buf[1].toInt() == 0) {
          val reply = Handshake(handshakeType = HandshakeType.CONCLUSION, srtSocketId = 77)
          reply.write(0, 0)
          val data = reply.getData()
          socket.send(DatagramPacket(data, data.size, packet.socketAddress))
        }
      }
    }

    val url get() = "srt://127.0.0.1:${socket.localPort}/test?latency=120"

    fun close() {
      running.set(false)
      socket.close()
      worker.join(1_000)
    }
  }

  /** Records each answer with the tag it carried; can hold the first success until released. */
  private class TagChecker : ConnectChecker {
    val answers = CopyOnWriteArrayList<Pair<String, Any?>>()
    val firstSuccessEntered = CountDownLatch(1)
    val releaseFirstSuccess = CountDownLatch(1)
    val disconnectEntered = CountDownLatch(1)
    val releaseDisconnect = CountDownLatch(1)
    @Volatile var holdFirstSuccess = false
    @Volatile var holdDisconnect = false
    @Volatile private var successes = 0

    override fun onConnectionStarted(url: String) {
      answers += "started" to ConnectTag.current()
    }

    override fun onConnectionSuccess() {
      successes++
      if (holdFirstSuccess && successes == 1) {
        firstSuccessEntered.countDown()
        releaseFirstSuccess.await(20, TimeUnit.SECONDS)
      }
      // Read after the hold: the tag the answer carries when it is finally delivered.
      answers += "success" to ConnectTag.current()
    }

    override fun onConnectionFailed(reason: String) {
      answers += "failed" to ConnectTag.current()
    }

    val disconnects = java.util.concurrent.atomic.AtomicInteger(0)

    // GPX R86 — the tag each close carried.
    val closeTags = CopyOnWriteArrayList<Any?>()

    override fun onDisconnect() {
      closeTags += ConnectTag.current()
      disconnects.incrementAndGet()
      if (holdDisconnect) {
        holdDisconnect = false
        disconnectEntered.countDown()
        releaseDisconnect.await(20, TimeUnit.SECONDS)
      }
    }

    override fun onNewBitrate(bitrate: Long) {}
    override fun onAuthError() {}
    override fun onAuthSuccess() {}
  }

  private var server: LoopbackServer? = null

  @Before
  fun setUp() {
    Dispatchers.setMain(UnconfinedTestDispatcher())
    server = LoopbackServer()
  }

  @After
  fun tearDown() {
    server?.close()
    Dispatchers.resetMain()
  }

  private fun senderOf(client: SrtClient): SrtSender =
    SrtClient::class.java.getDeclaredField("srtSender").apply { isAccessible = true }.get(client) as SrtSender

  private fun running(client: SrtClient): Boolean =
    BaseSender::class.java.getDeclaredField("running").apply { isAccessible = true }.getBoolean(senderOf(client))

  private fun waitUntil(what: String, condition: () -> Boolean) {
    val end = System.currentTimeMillis() + 15_000
    while (!condition()) {
      assertTrue("timed out waiting for: $what", System.currentTimeMillis() < end)
      Thread.sleep(10)
    }
  }

  private fun await(what: String, latch: CountDownLatch) =
    assertTrue("timed out waiting for: $what", latch.await(20, TimeUnit.SECONDS))

  private fun stopLeakedSender(client: SrtClient) = runBlocking { senderOf(client).stop() }

  /** Stops the client and waits for the stop to report, so nothing reaches the main dispatcher after the test. */
  private fun stopAndWait(client: SrtClient, checker: TagChecker) {
    val before = checker.disconnects.get()
    client.disconnect()
    waitUntil("the closing stop finished") { checker.disconnects.get() > before }
    stopLeakedSender(client)
  }

  @Test
  fun `a tagged connect's answers carry its tag and the caller's thread is left as it was`() {
    val checker = TagChecker()
    val client = SrtClient(checker)
    try {
      ConnectTag.withTag("A") { client.connect(server!!.url) }
      assertEquals(null, ConnectTag.current())
      waitUntil("streaming") { running(client) }
      assertEquals(listOf<Pair<String, Any?>>("started" to "A", "success" to "A"), checker.answers.toList())
    } finally {
      stopAndWait(client, checker)
    }
  }

  @Test
  fun `an answer delivered after the next connect started still carries its own connect's tag`() {
    val checker = TagChecker().apply { holdFirstSuccess = true }
    val client = SrtClient(checker)
    try {
      ConnectTag.withTag("A") { client.connect(server!!.url) }
      await("the first connect's success is being delivered", checker.firstSuccessEntered)

      // The stop cancels connect A's job, and connect B starts while A's answer is still held.
      client.disconnect()
      ConnectTag.withTag("B") { client.connect(server!!.url) }
      waitUntil("connect B streaming") { running(client) }

      checker.releaseFirstSuccess.countDown()
      waitUntil("connect A's held answer delivered") { checker.answers.count { it.first == "success" } == 2 }
      assertEquals("B's answers carry B", listOf<Any?>("B", "B"), checker.answers.filter { it.second == "B" }.map { it.second })
      assertEquals(
        "A's answers carry A, the held one included",
        listOf("started", "success"),
        checker.answers.filter { it.second == "A" }.map { it.first },
      )
    } finally {
      checker.releaseFirstSuccess.countDown()
      stopAndWait(client, checker)
    }
  }

  @Test
  fun `a connect deferred behind a stop keeps its tag`() {
    val checker = TagChecker()
    val client = SrtClient(checker)
    try {
      ConnectTag.withTag("A") { client.connect(server!!.url) }
      waitUntil("connect A streaming") { running(client) }

      checker.holdDisconnect = true
      ConnectTag.withTag("S") { client.disconnect() }
      await("the stop is running", checker.disconnectEntered)
      ConnectTag.withTag("B") { client.connect(server!!.url) }
      checker.releaseDisconnect.countDown()

      waitUntil("the deferred connect streaming") { checker.answers.count { it.first == "success" } == 2 }
      assertEquals(
        listOf<Pair<String, Any?>>("started" to "A", "success" to "A", "started" to "B", "success" to "B"),
        checker.answers.toList(),
      )
      // GPX R86 — the stop's close carries the stop's tag; the connect it held, started from that stop's teardown,
      // still answers with its own.
      assertEquals(listOf<Any?>("S"), checker.closeTags.toList())
    } finally {
      checker.releaseDisconnect.countDown()
      stopAndWait(client, checker)
    }
  }

  @Test
  fun `a retry keeps the tag of the connect it retries`() {
    val checker = TagChecker()
    val client = SrtClient(checker)
    try {
      ConnectTag.withTag("A") { client.connect(server!!.url) }
      waitUntil("connect A streaming") { running(client) }

      // A retry started outside any tag, as a retry policy's own thread would.
      client.reConnect(50)
      waitUntil("the retry connected") { checker.answers.count { it.first == "success" } == 2 }

      assertEquals(
        listOf<Pair<String, Any?>>("started" to "A", "success" to "A", "started" to "A", "success" to "A"),
        checker.answers.toList(),
      )
    } finally {
      stopAndWait(client, checker)
    }
  }

  /** GPX R86 — a stop's close carries the tag of the `disconnect()` call; one made outside any tag carries none. */
  @Test
  fun `a stop's close carries the tag of the call that stopped it`() {
    val checker = TagChecker()
    val client = SrtClient(checker)
    try {
      ConnectTag.withTag("A") { client.connect(server!!.url) }
      waitUntil("streaming") { running(client) }

      ConnectTag.withTag("S1") { client.disconnect() }
      waitUntil("the first stop reported") { checker.disconnects.get() == 1 }
      ConnectTag.withTag("A2") { client.connect(server!!.url) }
      waitUntil("streaming again") { running(client) }
      client.disconnect()
      waitUntil("the second stop reported") { checker.disconnects.get() == 2 }

      assertEquals(listOf<Any?>("S1", null), checker.closeTags.toList())
      assertEquals(null, ConnectTag.current())
    } finally {
      stopLeakedSender(client)
    }
  }

  /** GPX R86 — a connect asked with no tag behind a tagged stop carries no tag, not the stop's. */
  @Test
  fun `an untagged connect held behind a tagged stop does not take the stop's tag`() {
    val checker = TagChecker()
    val client = SrtClient(checker)
    try {
      ConnectTag.withTag("A") { client.connect(server!!.url) }
      waitUntil("connect A streaming") { running(client) }

      checker.holdDisconnect = true
      ConnectTag.withTag("S") { client.disconnect() }
      await("the stop is running", checker.disconnectEntered)
      client.connect(server!!.url)
      checker.releaseDisconnect.countDown()

      waitUntil("the deferred connect streaming") { checker.answers.count { it.first == "success" } == 2 }
      assertEquals(listOf<Pair<String, Any?>>("started" to null, "success" to null), checker.answers.drop(2))
      assertEquals(listOf<Any?>("S"), checker.closeTags.toList())
    } finally {
      checker.releaseDisconnect.countDown()
      stopAndWait(client, checker)
    }
  }
}
