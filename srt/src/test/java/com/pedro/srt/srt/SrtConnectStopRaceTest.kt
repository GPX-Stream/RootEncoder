package com.pedro.srt.srt

import com.pedro.common.ConnectChecker
import com.pedro.common.StreamingStatsMonitor
import com.pedro.common.base.BaseSender
import com.pedro.common.base.ConnectGate
import com.pedro.srt.srt.packets.control.handshake.Handshake
import com.pedro.srt.srt.packets.control.handshake.HandshakeType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import com.pedro.common.base.TeardownTrace

/**
 * GPX R63 — whether a stop that lands between `onConnectionSuccess` and `srtSender.start()` leaves a
 * sender running (fork plan, R63). This drives the real [SrtClient] against a loopback UDP server that
 * completes the SRT handshake, the way `SrtInboundSilenceTest` does.
 *
 * The stop is placed with the [ConnectChecker], as in the WHIP test of R62: `disconnect(true)` calls
 * `onDisconnect` after it has read `isStreaming` for the sender-stop guard and before it cancels the
 * connect job. Holding the connect job inside `onConnectionSuccess` and `disconnect()` inside
 * `onDisconnect` puts the stop exactly in the window, with no timing.
 *
 * GPX R65 — the stop cancels the connect job when it begins (before the sender-stop guard), so a
 * job held in a callback starts no sender; the first test checks that. A job already inside the
 * sender's `start()` is the second case, held there by its stats reset, and the stop's last sender
 * stop ends it. The R65 tests below cover a connect during a stop, the
 * stop's capped wait and the retry path (fork plan, R65).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SrtConnectStopRaceTest {

  /** Answers every handshake with a CONCLUSION and says nothing else. */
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

  /** Holds the connect job inside `onConnectionSuccess` and, if asked, `disconnect()` inside `onDisconnect`. */
  private class GatedChecker : ConnectChecker {
    val successEntered = CountDownLatch(1)
    val releaseSuccess = CountDownLatch(1)
    val disconnectEntered = CountDownLatch(1)
    val releaseDisconnect = CountDownLatch(1)
    @Volatile var gateDisconnect = false
    val disconnects = AtomicInteger(0)
    val failures = CopyOnWriteArrayList<String>()

    // GPX R65 — every url `onConnectionStarted` was called with, in order, and the successes.
    val startedUrls = CopyOnWriteArrayList<String>()
    val successes = AtomicInteger(0)

    // GPX R65 — with true, only the first `onConnectionSuccess` waits on `releaseSuccess`; later
    // connects pass through. Lets a test hold one stale connect job while a later one streams.
    @Volatile var gateFirstSuccessOnly = false

    // GPX R65 — runs inside `onDisconnect`: the app's pattern of starting the next connect from it.
    @Volatile var onDisconnectHook: (() -> Unit)? = null

    override fun onConnectionStarted(url: String) {
      startedUrls.add(url)
    }

    override fun onConnectionSuccess() {
      val n = successes.incrementAndGet()
      successEntered.countDown()
      if (gateFirstSuccessOnly && n > 1) return
      releaseSuccess.await(20, TimeUnit.SECONDS)
    }

    override fun onConnectionFailed(reason: String) {
      println("GPX R63 onConnectionFailed: $reason")
      failures.add(reason)
    }

    override fun onNewBitrate(bitrate: Long) {}

    override fun onDisconnect() {
      disconnects.incrementAndGet()
      onDisconnectHook?.invoke()
      if (gateDisconnect) {
        disconnectEntered.countDown()
        releaseDisconnect.await(20, TimeUnit.SECONDS)
      }
    }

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

  private fun field(client: SrtClient, name: String): Any? =
    SrtClient::class.java.getDeclaredField(name).apply { isAccessible = true }.get(client)

  private fun senderOf(client: SrtClient): SrtSender = field(client, "srtSender") as SrtSender

  private fun running(client: SrtClient): Boolean =
    BaseSender::class.java.getDeclaredField("running").apply { isAccessible = true }.getBoolean(senderOf(client))

  private fun connectJob(client: SrtClient): Job? = field(client, "job") as Job?

  private fun waitUntil(what: String, timeoutMs: Long = 15_000, condition: () -> Boolean) {
    val end = System.currentTimeMillis() + timeoutMs
    while (!condition()) {
      assertTrue("timed out waiting for: $what", System.currentTimeMillis() < end)
      Thread.sleep(10)
    }
  }

  // GPX patch — the end of a stop is an event, not a length of time: the gate stops reporting
  // "stopping" in the same locked step that starts a deferred connect.
  private fun stopping(client: SrtClient): Boolean = (field(client, "gate") as ConnectGate).stopping()

  /** Connect jobs still alive in the client's current scope. A connect that was started is one. */
  private fun liveConnectJobs(client: SrtClient): Int =
    (field(client, "scope") as CoroutineScope).coroutineContext[Job]!!.children.count { !it.isCompleted }

  private fun await(what: String, latch: CountDownLatch) =
    assertTrue("timed out waiting for: $what", latch.await(20, TimeUnit.SECONDS))

  private fun stopLeakedSender(client: SrtClient) = runBlocking { senderOf(client).stop() }

  /**
   * GPX R63 — a stop that arrives after `onConnectionSuccess` has been called and before
   * `srtSender.start()` leaves no sender running, and a second `disconnect()` is harmless. Without the
   * fix the connect job starts the sender after the stop's sender-stop guard has already run, and
   * nothing stops it afterwards.
   */
  @Test
  fun `a stop between onConnectionSuccess and sender start leaves no sender running`() {
    val checker = GatedChecker().apply { gateDisconnect = true }
    val client = SrtClient(checker)
    try {
      client.connect(server!!.url)
      await("onConnectionSuccess entered", checker.successEntered)

      // The stop begins: it reads isStreaming (true, so it would stop a running sender, but none is
      // running yet), closes the socket, sets isStreaming false and stops at onDisconnect.
      val scopeAtStop = field(client, "scope")
      client.disconnect()
      await("onDisconnect entered", checker.disconnectEntered)
      assertFalse("the stop already set isStreaming false", client.isStreaming)
      assertFalse("no sender is running yet", running(client))
      // GPX R65 — the stop cancels the connect job at its very top, so the job is already cancelled
      // here, where it used to be still live (which is what let it start the sender after the guard).
      assertTrue("the stop cancelled the connect job first", connectJob(client)!!.isCancelled)

      // The connect job resumes from the callback, is found cancelled and never starts the sender.
      checker.releaseSuccess.countDown()
      waitUntil("connect job finished") { connectJob(client)!!.isCompleted }
      assertFalse("the cancelled job did not start the sender", running(client))

      // Let the stop finish. The stop's last step replaces its scope, after the tail sender stop, so
      // a new scope means the stop is over. The job field is cleared before that tail stop.
      checker.releaseDisconnect.countDown()
      waitUntil("stop finished") { field(client, "scope") !== scopeAtStop }

      assertFalse("sender left running after the stop finished", running(client))
      assertFalse(client.isStreaming)

      // A second stop is harmless.
      val before = checker.disconnects.get()
      val scopeBefore = field(client, "scope")
      client.disconnect()
      waitUntil("second disconnect reached onDisconnect") { checker.disconnects.get() > before }
      // the last thing disconnect() does is replace its scope, so a new one means the stop is over
      waitUntil("second stop finished") { field(client, "scope") !== scopeBefore }
      assertFalse("sender running after the second disconnect", running(client))
      assertEquals(emptyList<String>(), checker.failures.toList())
    } finally {
      stopLeakedSender(client)
    }
  }

  /**
   * GPX R63 — the neighbouring case is safe. A stop that lands while `onConnectionSuccess` is still
   * running is seen: `withContext` throws the cancellation when the callback returns, so
   * `srtSender.start()` is never reached.
   */
  @Test
  fun `a stop while onConnectionSuccess is still running does not start the sender`() {
    val checker = GatedChecker()
    val client = SrtClient(checker)
    try {
      client.connect(server!!.url)
      await("onConnectionSuccess entered", checker.successEntered)

      client.disconnect()
      // GPX R65 — disconnect() cancels the connect job as it begins, then waits for it.
      waitUntil("connect job cancelled by the stop") { connectJob(client)?.isCancelled == true }

      checker.releaseSuccess.countDown()
      waitUntil("stop finished") { connectJob(client) == null }

      assertFalse("sender must not be running", running(client))
      assertFalse(client.isStreaming)
      assertEquals(emptyList<String>(), checker.failures.toList())
    } finally {
      stopLeakedSender(client)
    }
  }

  /**
   * GPX R63 — the stop's last sender stop. A connect job that is already past its cancellation checks,
   * inside the sender's `start()`, marks the sender running after the stop's first sender stop has
   * run. The start is held at the stats reset, the last thing it does before that.
   */
  @Test
  fun `a stop that lands inside sender start leaves no sender running`() {
    val checker = GatedChecker().apply {
      gateDisconnect = true
      releaseSuccess.countDown()
    }
    val client = SrtClient(checker)
    val startEntered = CountDownLatch(1)
    val releaseStart = CountDownLatch(1)
    val monitor = mock<StreamingStatsMonitor>()
    doAnswer {
      startEntered.countDown()
      releaseStart.await(20, TimeUnit.SECONDS)
      null
    }.whenever(monitor).reset()
    BaseSender::class.java.getDeclaredField("streamingStatsMonitor").apply { isAccessible = true }
      .set(senderOf(client), monitor)
    try {
      client.connect(server!!.url)
      await("sender start entered", startEntered)

      val scopeAtStop = field(client, "scope")
      client.disconnect()
      // the stop's first sender stop has run by the time it reports onDisconnect
      await("onDisconnect entered", checker.disconnectEntered)
      assertFalse("the sender has not marked itself running yet", running(client))
      // the stop closed the socket; the sender that is about to start gets none, so it sends nothing
      senderOf(client).socket = null
      releaseStart.countDown()
      waitUntil("the held start marked the sender running") { running(client) }

      checker.releaseDisconnect.countDown()
      waitUntil("stop finished") { field(client, "scope") !== scopeAtStop }
      assertFalse("sender left running after the stop finished", running(client))
      assertFalse(client.isStreaming)
    } finally {
      releaseStart.countDown()
      checker.releaseDisconnect.countDown()
      stopLeakedSender(client)
    }
  }

  private fun assertStreaming(client: SrtClient, checker: GatedChecker) {
    waitUntil("sender running") { running(client) }
    assertTrue("isStreaming", client.isStreaming)
    assertEquals(emptyList<String>(), checker.failures.toList())
  }

  /**
   * GPX R65 — a `connect()` that lands inside a stop is deferred: the client remembers it and runs it
   * after the teardown, through the normal connect path, so it streams. The first connect job, held
   * inside `onConnectionSuccess`, is cancelled by the stop and never starts a sender, and the socket
   * field ends up holding only the second connection's socket.
   */
  @Test
  fun `a connect during a stop is deferred and then streams`() {
    val checker = GatedChecker().apply { gateDisconnect = true }
    val client = SrtClient(checker)
    try {
      client.connect(server!!.url)
      await("onConnectionSuccess entered", checker.successEntered)
      val firstSocket = field(client, "socket")

      client.disconnect()
      await("onDisconnect entered", checker.disconnectEntered)
      assertFalse("the stop already set isStreaming false", client.isStreaming)

      client.connect(server!!.url)
      assertFalse("a deferred connect is not streaming yet", client.isStreaming)
      assertEquals("a deferred connect has not started", 1, checker.startedUrls.size)

      checker.releaseSuccess.countDown()
      checker.releaseDisconnect.countDown()
      waitUntil("the deferred connect started") { checker.startedUrls.size == 2 }
      assertStreaming(client, checker)
      assertEquals("the stop raised onDisconnect once", 1, checker.disconnects.get())
      assertTrue("the second connection has its own socket", field(client, "socket") !== firstSocket)
      assertFalse("the cancelled first connection's socket was closed", (firstSocket as com.pedro.srt.utils.SrtSocket).isConnected())
      assertTrue("the second connection's socket is open", (field(client, "socket") as com.pedro.srt.utils.SrtSocket).isConnected())

      checker.gateDisconnect = false
      client.disconnect()
      waitUntil("second stop finished") { checker.disconnects.get() == 2 && !client.isStreaming }
      assertFalse(running(client))
    } finally {
      stopLeakedSender(client)
    }
  }

  /** GPX R65 — two connects while stopping: the latest url runs, once. */
  @Test
  fun `two connects during a stop run only the latest`() {
    val checker = GatedChecker().apply {
      gateDisconnect = true
      releaseSuccess.countDown()
    }
    val client = SrtClient(checker)
    try {
      client.connect(server!!.url)
      waitUntil("running") { running(client) }

      client.disconnect()
      await("onDisconnect entered", checker.disconnectEntered)
      client.connect(server!!.url + "&n=first")
      client.connect(server!!.url + "&n=latest")
      checker.releaseDisconnect.countDown()

      waitUntil("the deferred connect started") { checker.startedUrls.size == 2 }
      assertStreaming(client, checker)
      assertEquals("one connect job", 1, liveConnectJobs(client))
      assertEquals(listOf(server!!.url, server!!.url + "&n=latest"), checker.startedUrls.toList())
    } finally {
      stopLeakedSender(client)
    }
  }

  /** GPX R65 — a connect deferred by a stop, then a stop: the stop wins, nothing starts. */
  @Test
  fun `a deferred connect then a disconnect starts nothing`() {
    val checker = GatedChecker().apply {
      gateDisconnect = true
      releaseSuccess.countDown()
    }
    val client = SrtClient(checker)
    try {
      client.connect(server!!.url)
      waitUntil("running") { running(client) }

      client.disconnect()
      await("onDisconnect entered", checker.disconnectEntered)
      client.connect(server!!.url + "&n=deferred")
      client.disconnect() // the stop wins: this drops the deferred connect
      checker.releaseDisconnect.countDown()

      waitUntil("both stops finished") { checker.disconnects.get() == 2 && !stopping(client) }
      assertEquals("no connect job", 0, liveConnectJobs(client))
      assertEquals("the deferred connect was dropped", listOf(server!!.url), checker.startedUrls.toList())
      assertFalse(client.isStreaming)
      assertFalse(running(client))
      assertEquals(emptyList<String>(), checker.failures.toList())
    } finally {
      stopLeakedSender(client)
    }
  }

  /** GPX R65 — the app's pattern: the next connect is started from inside `onDisconnect`. */
  @Test
  fun `a connect called from inside onDisconnect runs after the stop`() {
    val checker = GatedChecker().apply { releaseSuccess.countDown() }
    val client = SrtClient(checker)
    try {
      checker.onDisconnectHook = {
        checker.onDisconnectHook = null
        client.connect(server!!.url + "&n=again")
      }
      client.connect(server!!.url)
      waitUntil("running") { running(client) }

      client.disconnect()
      waitUntil("the connect from onDisconnect started") { checker.startedUrls.size == 2 }
      assertStreaming(client, checker)
      assertEquals(server!!.url + "&n=again", checker.startedUrls[1])
      assertEquals(1, checker.disconnects.get())
    } finally {
      stopLeakedSender(client)
    }
  }

  /** GPX R65 — `disconnect()` then `connect()` back to back on one thread, no gate: it streams. */
  @Test
  fun `a stop followed at once by a start streams`() {
    val checker = GatedChecker().apply { releaseSuccess.countDown() }
    val client = SrtClient(checker)
    try {
      client.connect(server!!.url)
      waitUntil("running") { running(client) }

      client.disconnect()
      client.connect(server!!.url + "&n=next")

      waitUntil("the second connect started") { checker.startedUrls.size == 2 }
      assertStreaming(client, checker)
      assertEquals(1, checker.disconnects.get())
    } finally {
      stopLeakedSender(client)
    }
  }

  /**
   * GPX R65 — a connect job stuck longer than the stop's capped wait does not hang the stop, and when
   * it wakes it writes nothing: the connect that follows keeps streaming.
   */
  @Test
  fun `a connect job that outlives the stop writes nothing`() {
    val checker = GatedChecker().apply { gateFirstSuccessOnly = true }
    val client = SrtClient(checker)
    try {
      client.connect(server!!.url)
      await("onConnectionSuccess entered", checker.successEntered) // held, and stays held

      val stale = connectJob(client)!!
      val started = System.currentTimeMillis()
      client.disconnect()
      client.connect(server!!.url + "&n=next")
      waitUntil("the connect after the stop started", 20_000) { checker.startedUrls.size == 2 }
      // GPX patch — the stop gives a stuck job 1 s; the rest is headroom for a loaded machine
      val tookMs = System.currentTimeMillis() - started
      assertTrue("the stop was held for the stuck job: $tookMs ms", tookMs < 2_500)
      assertStreaming(client, checker)

      checker.releaseSuccess.countDown()
      waitUntil("the stale job ended") { stale.isCompleted }
      assertStreaming(client, checker)
      assertEquals(1, checker.disconnects.get())
    } finally {
      checker.releaseSuccess.countDown()
      stopLeakedSender(client)
    }
  }

  /** GPX R65 — a second `disconnect()` waits for the first teardown: only one runs at a time. */
  @Test
  fun `two disconnects do not interleave`() {
    val checker = GatedChecker().apply {
      gateDisconnect = true
      releaseSuccess.countDown()
    }
    val client = SrtClient(checker)
    try {
      client.connect(server!!.url)
      waitUntil("running") { running(client) }

      // GPX R85 — the teardown seam's reports, in order, show the second teardown waiting: it asks
      // for the lock while the first holds it, and gets it only after the first is let go.
      val trace = CopyOnWriteArrayList<String>()
      val secondWaiting = CountDownLatch(1)
      client.teardownTrace = { step ->
        trace += step.name
        if (step == TeardownTrace.WAITING && trace.count { it == "WAITING" } == 2) secondWaiting.countDown()
      }
      client.disconnect()
      await("first onDisconnect entered", checker.disconnectEntered)
      client.disconnect()
      await("the second teardown asked for the lock", secondWaiting)
      assertEquals("the second teardown waits for the first", 1, checker.disconnects.get())

      trace += "first let go"
      checker.releaseDisconnect.countDown()
      waitUntil("both teardowns finished") { checker.disconnects.get() == 2 && !stopping(client) }
      assertEquals(listOf("WAITING", "ACQUIRED", "WAITING", "first let go", "ACQUIRED"), trace.toList())
      assertFalse(client.isStreaming)
      assertFalse(running(client))
      assertEquals(emptyList<String>(), checker.failures.toList())
    } finally {
      stopLeakedSender(client)
    }
  }

  /** GPX R65 — the retry path: `reConnect` stops, waits, then connects again with the same callbacks. */
  @Test
  fun `a retry stops and connects again`() {
    val checker = GatedChecker().apply { releaseSuccess.countDown() }
    val client = SrtClient(checker)
    try {
      client.connect(server!!.url)
      waitUntil("running") { running(client) }

      client.reConnect(200)
      waitUntil("the retry connect started") { checker.startedUrls.size == 2 }
      assertStreaming(client, checker)
      assertEquals("a retry's teardown raises no onDisconnect", 0, checker.disconnects.get())
    } finally {
      stopLeakedSender(client)
    }
  }

  /** GPX R65 — a user stop during a retry's wait between its stop and its connect: nothing connects. */
  @Test
  fun `a user stop during a retry backoff cancels the retry connect`() {
    val checker = GatedChecker().apply { releaseSuccess.countDown() }
    val client = SrtClient(checker)
    try {
      client.connect(server!!.url)
      waitUntil("running") { running(client) }

      client.reConnect(1_500)
      val retry = field(client, "jobRetry") as Job
      waitUntil("the retry's teardown stopped the sender") { !running(client) }
      client.disconnect()
      waitUntil("the stop finished") { checker.disconnects.get() == 1 && !stopping(client) }
      waitUntil("the retry job ended") { retry.isCompleted }
      assertEquals("the retry connect never ran", 0, liveConnectJobs(client))

      assertEquals("the retry connect never ran", 1, checker.startedUrls.size)
      assertFalse(client.isStreaming)
      assertFalse(running(client))
      assertEquals(emptyList<String>(), checker.failures.toList())
    } finally {
      stopLeakedSender(client)
    }
  }

  /** GPX R65 — `reConnect` arriving while a user stop runs does nothing. */
  @Test
  fun `a retry that arrives during a stop does not start`() {
    val checker = GatedChecker().apply {
      gateDisconnect = true
      releaseSuccess.countDown()
    }
    val client = SrtClient(checker)
    try {
      client.connect(server!!.url)
      waitUntil("running") { running(client) }

      client.disconnect()
      await("onDisconnect entered", checker.disconnectEntered)
      client.reConnect(50)
      // GPX R85 — the retry was refused before it launched a job, not launched and then cancelled
      assertEquals("no retry job was started", 0, client.retryLaunches.get())
      // GPX patch — reConnect decides before it returns: a refused retry leaves no job, and a job it
      // did start is waited for, still inside the gated stop
      (field(client, "jobRetry") as Job?)?.let { retry -> waitUntil("the retry job ended") { retry.isCompleted } }
      assertEquals("the retry did not connect during the stop", 1, checker.startedUrls.size)
      checker.releaseDisconnect.countDown()
      waitUntil("stop finished") { !stopping(client) }
      assertEquals("no connect job", 0, liveConnectJobs(client))

      assertEquals(1, checker.startedUrls.size)
      assertFalse(client.isStreaming)
      assertFalse(running(client))
    } finally {
      stopLeakedSender(client)
    }
  }

  /**
   * GPX R65 — a retry's own `connect(url, true)` that lands inside a stop is dropped, not deferred:
   * the user stopped, so a retry must not bring the stream back. (A plain `connect(url)` in the same
   * place is deferred.)
   */
  @Test
  fun `a retry connect that lands inside a stop is dropped`() {
    val checker = GatedChecker().apply {
      gateDisconnect = true
      releaseSuccess.countDown()
    }
    val client = SrtClient(checker)
    try {
      client.connect(server!!.url)
      waitUntil("running") { running(client) }

      client.disconnect()
      await("onDisconnect entered", checker.disconnectEntered)
      client.connect(server!!.url + "&n=retry", true)
      checker.releaseDisconnect.countDown()
      waitUntil("stop finished") { !stopping(client) }
      assertEquals("no connect job", 0, liveConnectJobs(client))

      assertEquals("the retry connect was dropped", listOf(server!!.url), checker.startedUrls.toList())
      assertFalse(client.isStreaming)
      assertFalse(running(client))
    } finally {
      stopLeakedSender(client)
    }
  }

  /** GPX R63 — an ordinary connect and stop still stops the running sender, and reports nothing. */
  @Test
  fun `a connect then a stop stops the running sender`() {
    val checker = GatedChecker().apply { releaseSuccess.countDown() }
    val client = SrtClient(checker)
    try {
      client.connect(server!!.url)
      waitUntil("sender running after connect") { running(client) }

      client.disconnect()
      waitUntil("stop finished") { connectJob(client) == null && checker.disconnects.get() == 1 }

      assertFalse("sender must not be running", running(client))
      assertFalse(client.isStreaming)
      assertEquals(emptyList<String>(), checker.failures.toList())
    } finally {
      stopLeakedSender(client)
    }
  }

  /** GPX R63 — a real connect error is reported once, and the stop that follows adds no second report. */
  @Test
  fun `a real connect error is reported once`() {
    val checker = GatedChecker()
    val client = SrtClient(checker)
    try {
      // a malformed endpoint (no stream id) fails before any socket is opened
      client.connect("srt://127.0.0.1:9")
      waitUntil("connect error reported") { checker.failures.isNotEmpty() }

      client.disconnect()
      waitUntil("stop finished") { checker.disconnects.get() == 1 && !stopping(client) }

      assertEquals(1, checker.failures.size)
      assertTrue(checker.failures[0], checker.failures[0].startsWith("Endpoint malformed"))
      assertFalse(running(client))
    } finally {
      stopLeakedSender(client)
    }
  }
}
