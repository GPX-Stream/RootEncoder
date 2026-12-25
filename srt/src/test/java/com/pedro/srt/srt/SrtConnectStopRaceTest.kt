package com.pedro.srt.srt

import com.pedro.common.ConnectChecker
import com.pedro.common.base.TeardownTrace
import com.pedro.common.race.InboundSilenceContract
import com.pedro.srt.srt.packets.control.handshake.Handshake
import com.pedro.srt.srt.packets.control.handshake.HandshakeType
import kotlin.concurrent.thread
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

/** GPX R63, R65 — the shared connect and stop races and the silence contract, on the real [SrtClient]. */
class SrtConnectStopRaceTest : InboundSilenceContract<SrtClient>() {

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


  private var server: LoopbackServer? = null

  override fun startPeer() { server = LoopbackServer() }
  override fun closePeer() { server?.close() }
  override val url get() = server!!.url
  override fun urlTagged(tag: String) = "$url&n=$tag"
  // a malformed endpoint (no stream id) fails before any socket is opened
  override val unreachableUrl = "srt://127.0.0.1:9"
  override val unreachableFailure = "Endpoint malformed"

  override fun client(checker: ConnectChecker): SrtClient = SrtClient(checker)
  override fun connect(client: SrtClient, url: String) = client.connect(url)
  override fun retryConnect(client: SrtClient, url: String) = client.connect(url, true)
  override fun stop(client: SrtClient) = client.disconnect()
  override fun reconnect(client: SrtClient, delayMs: Long) = client.reConnect(delayMs)
  override fun streaming(client: SrtClient) = client.isStreaming
  override fun retryLaunches(client: SrtClient) = client.retryLaunches.get()
  override fun onTeardown(client: SrtClient, listener: (TeardownTrace) -> Unit) { client.teardownTrace = listener }
  override val senderField = "srtSender"
  override val socketField = "socket"
  override fun isOpen(socket: Any) = (socket as com.pedro.srt.utils.SrtSocket).isConnected()

  // the stop closed the socket; the sender that is about to start gets none, so it sends nothing
  override fun beforeHeldStartGoesOn(client: SrtClient) { (senderOf(client) as SrtSender).socket = null }

  override fun silence(client: SrtClient) = client.getInboundSilenceMs()
  override fun useClock(client: SrtClient, now: () -> Long) { client.nowMs = now }
  // finding R6-2: a reading of the old session is still answered while a retry waits. It is not always the whole
  // silence: a read that returns during the teardown can stamp it again.
  override val backoffKeepsAReading = true
}
