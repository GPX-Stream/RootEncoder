package com.pedro.whip

import com.pedro.common.ConnectChecker
import com.pedro.common.base.TeardownTrace
import com.pedro.common.race.InboundSilenceContract
import com.pedro.common.socket.base.UdpPacket
import com.pedro.common.socket.base.UdpStreamSocket
import com.pedro.whip.dtls.CryptoUtils
import com.pedro.whip.dtls.DtlsConnection
import com.pedro.whip.dtls.DtlsServerConnection
import com.pedro.whip.dtls.DtlsTransport
import com.pedro.whip.dtls.SrtpKeys
import com.pedro.whip.utils.Constants
import com.pedro.whip.utils.InboundSilenceTracker
import com.pedro.whip.webrtc.stun.HeaderType
import com.pedro.whip.webrtc.stun.StunCommand
import com.pedro.whip.webrtc.stun.StunHeader
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * GPX R62, R65 — the shared connect and stop races and the silence contract on the real [WhipClient], against a
 * fake ingest built from the fork's own classes, plus what only WHIP has.
 */
class WhipConnectStopRaceTest : InboundSilenceContract<WhipClient>() {

  /** Sends what the DTLS server writes back to the client, from the peer's UDP socket. */
  private class PeerSocket(private val udp: DatagramSocket) : UdpStreamSocket() {
    @Volatile var client: InetSocketAddress? = null

    override suspend fun write(bytes: ByteArray) {
      val to = client ?: return
      udp.send(DatagramPacket(bytes, bytes.size, to))
    }

    override suspend fun write(bytes: ByteArray, host: String, port: Int) = write(bytes)
    override suspend fun bind() {}
    override suspend fun read(): ByteArray = ByteArray(0)
    override suspend fun readPacket(): UdpPacket = throw UnsupportedOperationException()
    override suspend fun setRemoteAddress(host: String, port: Int) {}
    override suspend fun getLocalHost(): String = ""
    override suspend fun getLocalPort(): Int = 0
    override suspend fun connect() {}
    override suspend fun close() {}
    override fun isConnected(): Boolean = true
    override fun isReachable(): Boolean = true
  }

  /** A WHIP ingest on this machine: answers the offer, the STUN checks and the DTLS handshake. */
  private class FakeIngest(localIp: String) {
    private val udp = DatagramSocket(InetSocketAddress(InetAddress.getByName(localIp), 0))
    private val peerSocket = PeerSocket(udp)
    private val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val cert = CryptoUtils.generateCert("fake-ingest", BcTlsCrypto(SecureRandom()))
    private val peerFingerprint = MessageDigest.getInstance("SHA-256").digest(cert.certificate.encoded)
      .joinToString(":") { "%02X".format(it) }
    @Volatile private var closed = false
    @Volatile var serverKeys: SrtpKeys? = null
    @Volatile var active = false
    @Volatile var offerText = ""
    val media = CopyOnWriteArrayList<ByteArray>()
    fun sendToClient(b: ByteArray) { udp.send(DatagramPacket(b, b.size, peerSocket.client)) }
    // GPX R77 — how long the ingest holds a DELETE before it answers, and how many DELETEs it has
    // received, with the session path of the last one.
    @Volatile var deleteDelayMs = 0L
    val deletes = AtomicInteger(0)
    @Volatile var lastDeletePath: String? = null
    @Volatile private var dtlsServer: DtlsServerConnection? = null
    private val localIp = localIp

    val url: String get() = "http://127.0.0.1:${http.address.port}/whip"

    fun start() {
      http.createContext("/") { ex -> handle(ex) }
      http.start()
    }

    private fun handle(ex: HttpExchange) {
      ex.use {
        if (ex.requestMethod == "POST") {
          val offer = ex.requestBody.readBytes().decodeToString()
          offerText = offer
          val clientFingerprint = offer.lines().map { it.trim() }
            .first { it.startsWith("a=fingerprint:sha-256") }.removePrefix("a=fingerprint:sha-256").trim()
          startPeer(clientFingerprint)
          val answer = "v=0\r\no=- 1 1 IN IP4 $localIp\r\ns=-\r\nt=0 0\r\n" +
            "a=ice-lite\r\n" +
            "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n" +
            "a=ice-ufrag:srvfrag\r\n" +
            "a=ice-pwd:srvpassword0123456789ab\r\n" +
            "a=fingerprint:sha-256 $peerFingerprint\r\n" +
            "a=setup:${if (active) "active" else "passive"}\r\n" +
            "a=mid:0\r\n" +
            "a=candidate:0 1 udp 2130706431 $localIp ${udp.localPort} typ host generation 0\r\n"
          val body = answer.toByteArray()
          ex.responseHeaders.add("Location", "/whip/session1")
          ex.sendResponseHeaders(201, body.size.toLong())
          ex.responseBody.write(body)
        } else {
          if (ex.requestMethod == "DELETE") {
            lastDeletePath = ex.requestURI.path
            deletes.incrementAndGet()
            Thread.sleep(deleteDelayMs)
          }
          ex.sendResponseHeaders(200, -1)
        }
      }
    }

    // GPX R65 — one reader thread for the life of the ingest, handing datagrams to the current
    // session's transport, so a second connect (a new offer) gets its own DTLS session on the same
    // UDP socket instead of racing the first session's reader for packets.
    @Volatile private var transport: DtlsTransport? = null
    private var reader: Thread? = null

    private fun startReader() {
      if (reader != null) return
      reader = Thread {
        val buf = ByteArray(2048)
        while (!closed) {
          val packet = DatagramPacket(buf, buf.size)
          try {
            udp.receive(packet)
          } catch (_: SocketException) {
            return@Thread
          }
          peerSocket.client = InetSocketAddress(packet.address, packet.port)
          val data = packet.data.copyOf(packet.length)
          val first = data[0].toInt() and 0xFF
          if (first in 128..191) {
            if ((data[1].toInt() and 0xFF) !in 192..223) media.add(data)
          } else if (first in 20..63) {
            transport?.enqueue(data)
          } else if (first < 4 && data.size >= 20) {
            val id = data.copyOfRange(8, 20)
            val reply = StunCommand(
              StunHeader(HeaderType.SUCCESS, 0, Constants.MAGIC_COOKIE, id), listOf(),
              useIntegrity = false, useFingerprint = false
            ).toByteArray()
            udp.send(DatagramPacket(reply, reply.size, packet.socketAddress))
          }
        }
      }.apply { isDaemon = true; start() }
    }

    private fun startPeer(clientFingerprint: String) {
      runCatching { dtlsServer?.close() }
      val transport = DtlsTransport(peerSocket)
      this.transport = transport
      startReader()
      val cb = object : DtlsConnection.Callback {
        override fun onHandshakeComplete(keys: SrtpKeys) { serverKeys = keys }
        override fun onHandshakeFailed(reason: String?) { println("handshake failed $reason") }
      }
      if (active) {
        com.pedro.whip.dtls.DtlsClientConnection(cert, clientFingerprint).start(transport, cb)
      } else {
        dtlsServer = DtlsServerConnection(cert, clientFingerprint)
        dtlsServer!!.start(transport, cb)
      }
    }

    fun close() {
      closed = true
      runCatching { dtlsServer?.close() }
      runCatching { udp.close() }
      runCatching { http.stop(0) }
    }
  }


  private var ingest: FakeIngest? = null

  override fun startPeer() {
    // The client drops loopback candidates, so the fake ingest needs a non-loopback address. A VPN
    // tunnel (point-to-point) address cannot be sent to from a wildcard-bound socket, so skip those.
    val ip = java.net.NetworkInterface.getNetworkInterfaces().toList()
      .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
      .flatMap { nic -> nic.inetAddresses.toList().map { nic.name to it } }
      .filter { (_, a) ->
        a is java.net.Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress && !a.hostAddress!!.endsWith(".0")
      }
      .let { all -> all.firstOrNull { it.first == "en0" } ?: all.firstOrNull() }
      ?.second?.hostAddress
    println("GPX R62 fake ingest address: $ip")
    assumeTrue("no non-loopback IPv4 address on this machine", ip != null)
    ingest = FakeIngest(ip!!).also { it.start() }
  }
  override fun closePeer() { ingest?.close() }
  override val url get() = ingest!!.url
  override fun urlTagged(tag: String) = "$url/$tag"
  // nothing listens on port 1, so the offer fails
  override val unreachableUrl = "http://127.0.0.1:1/whip"
  override val unreachableFailure = "Error configure stream, offer failed"

  override fun client(checker: ConnectChecker): WhipClient = WhipClient(checker).apply {
    setOnlyAudio(true) // no SPS wait
  }
  override fun connect(client: WhipClient, url: String) = client.connect(url)
  override fun retryConnect(client: WhipClient, url: String) = client.connect(url, true)
  override fun stop(client: WhipClient) = client.disconnect()
  override fun reconnect(client: WhipClient, delayMs: Long) = client.reConnect(delayMs)
  override fun streaming(client: WhipClient) = client.isStreaming
  override fun retryLaunches(client: WhipClient) = client.retryLaunches.get()
  override fun onTeardown(client: WhipClient, listener: (TeardownTrace) -> Unit) { client.teardownTrace = listener }
  override val senderField = "whipSender"
  override val socketField = "iceSocket"
  override fun isOpen(socket: Any) = (socket as UdpStreamSocket).isConnected()

  override fun assertNothingHeld(client: WhipClient) {
    assertEquals("no socket is held after the last stop", null, field(client, "iceSocket"))
  }

  override fun silence(client: WhipClient) = client.getInboundSilenceMs()
  override fun useClock(client: WhipClient, now: () -> Long) {
    WhipClient::class.java.getDeclaredField("inboundSilence").apply { isAccessible = true }
      .set(client, InboundSilenceTracker(now))
  }
  override val backoffKeepsAReading = false

  // GPX R90
  @Test
  fun `a nack from the ingest is answered by the real client`() = nackRun(false)

  @Test
  fun `a nack is answered when the client is the DTLS server`() = nackRun(true)

  private fun nackRun(active: Boolean) {
    ingest!!.active = active
    val checker = GatedChecker().apply { releaseSuccess.countDown() }
    val client = client(checker)
    try {
      client.connect(url)
      waitUntil("sender running") { running(client) }
      assertTrue(ingest!!.offerText, ingest!!.offerText.lines().any { it.trim() == "a=rtcp-fb:96 nack" })
      waitUntil("server keys") { ingest!!.serverKeys != null }
      val f = byteArrayOf(1, 5, 6, 7)
      senderOf(client).sendMediaFrame(ByteBuffer.wrap(f), com.pedro.common.frame.MediaFrame.Info(0, 4, 10_000, false), com.pedro.common.frame.MediaFrame.Type.AUDIO)
      waitUntil("media") { ingest!!.media.isNotEmpty() }
      val first = ingest!!.media[0]
      val seq = ((first[2].toInt() and 0xFF) shl 8) or (first[3].toInt() and 0xFF)
      val plain = ByteBuffer.allocate(16).put(0x81.toByte()).put(205.toByte()).putShort(3).putInt(9).put(first, 8, 4).putShort(seq.toShort()).putShort(0).array()
      val c = com.pedro.rtsp.utils.CryptoUtils(ingest!!.serverKeys!!.rtcp)
      val p = plain.copyOf(8) + c.encrypt(plain.copyOfRange(8, 16), c.generateIv(9, 3)) + ByteBuffer.allocate(4).putInt(3 or (1 shl 31)).array()
      ingest!!.sendToClient(p + c.calculateHmac(p))
      waitUntil("resend", 5_000) { ingest!!.media.size > 1 }
      org.junit.Assert.assertArrayEquals(first, ingest!!.media[1])
      assertEquals(emptyList<String>(), checker.failures.toList())
    } finally {
      runBlocking { senderOf(client).stop() }
      client.disconnect()
    }
  }

  /**
   * GPX R77 — a stop does not wait for the ingest's answer to the WHIP DELETE. The ingest here holds
   * the DELETE for 3 s: `onDisconnect` still arrives within a second of `disconnect()`, and the
   * DELETE still reaches the ingest, at the session the offer's answer named.
   */
  @Test
  fun `a stop reports disconnected while a slow DELETE is still in flight`() {
    val checker = GatedChecker().apply { releaseSuccess.countDown() }
    val client = client(checker)
    ingest!!.deleteDelayMs = 3_000
    try {
      client.connect(url)
      waitUntil("running") { running(client) }

      val stopAt = System.nanoTime()
      client.disconnect()
      waitUntil("the stop reported disconnected", timeoutMs = 1_000) { checker.disconnects.get() == 1 }
      val tookMs = (System.nanoTime() - stopAt) / 1_000_000
      println("GPX R77 onDisconnect after $tookMs ms with a 3000 ms DELETE")

      assertFalse(client.isStreaming)
      assertFalse(running(client))
      waitUntil("the DELETE reached the ingest") { ingest!!.deletes.get() == 1 }
      assertEquals("/whip/session1", ingest!!.lastDeletePath)
      assertEquals(emptyList<String>(), checker.failures.toList())
    } finally {
      stopLeakedSender(client)
    }
  }
}
