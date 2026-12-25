package com.pedro.rtmp.rtmp

import com.pedro.common.ConnectChecker
import com.pedro.common.base.TeardownTrace
import com.pedro.common.race.ConnectStopRaceContract
import com.pedro.rtmp.FakeRtmpSocket
import com.pedro.rtmp.amf.AmfNull
import com.pedro.rtmp.amf.AmfNumber
import com.pedro.rtmp.amf.AmfObject
import com.pedro.rtmp.rtmp.chunk.ChunkStreamId
import com.pedro.rtmp.rtmp.chunk.ChunkType
import com.pedro.rtmp.rtmp.message.BasicHeader
import com.pedro.rtmp.rtmp.message.Command
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket

/** GPX R64, R65 — the shared connect and stop races on the real [RtmpClient]. */
class RtmpConnectStopRaceTest : ConnectStopRaceContract<RtmpClient>() {

  /** One RTMP ingest: handshake, then the three answers that take the client to "publishing". */
  private class FakeIngest {
    private val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
    val url get() = "rtmp://127.0.0.1:${server.localPort}/app/stream"

    // GPX R65 — serves every connection that arrives, one thread each, so a client that connects a
    // second time (a deferred connect, a retry) gets its own session.
    private val worker = thread(isDaemon = true) {
      try {
        while (true) {
          val client = server.accept()
          thread(isDaemon = true) {
            try {
              serve(client)
            } catch (_: Exception) {
              // closed by the client or by close()
            }
          }
        }
      } catch (_: Exception) {
        // closed by close()
      }
    }

    private fun InputStream.readFully(size: Int): ByteArray {
      val bytes = ByteArray(size)
      var done = 0
      while (done < size) {
        val n = read(bytes, done, size - done)
        if (n < 0) throw java.io.IOException("closed")
        done += n
      }
      return bytes
    }

    private fun serve(client: java.net.Socket) {
      val input = client.getInputStream()
      val output = client.getOutputStream()
      val c0c1 = input.readFully(1537)
      output.write(3)
      output.write(ByteArray(1536) { it.toByte() }) // S1
      output.write(c0c1, 1, 1536) // S2 echoes C1
      output.flush()
      input.readFully(1536) // C2
      input.read() // the first byte of the client's `connect`
      output.write(answers())
      output.flush()
      val sink = ByteArray(4096)
      while (input.read(sink) >= 0) {
        // the client's createStream, publish, metadata and anything it sends later
      }
    }

    private fun answers(): ByteArray = runBlocking {
      val socket = FakeRtmpSocket()
      val connectResult = Command("_result", 1, 0, 0,
        BasicHeader(ChunkType.TYPE_0, ChunkStreamId.OVER_CONNECTION.mark))
      connectResult.addData(AmfNull())
      // the client numbers its commands connect 1, releaseStream 2, FCPublish 3, createStream 4
      val createStreamResult = Command("_result", 4, 0, 0,
        BasicHeader(ChunkType.TYPE_0, ChunkStreamId.OVER_CONNECTION.mark))
      createStreamResult.addData(AmfNull())
      createStreamResult.addData(AmfNumber(1.0))
      val status = Command("onStatus", 0, 0, 1,
        BasicHeader(ChunkType.TYPE_0, ChunkStreamId.OVER_STREAM.mark))
      status.addData(AmfNull())
      status.addData(AmfObject().apply { setProperty("code", "NetStream.Publish.Start") })
      listOf(connectResult, createStreamResult, status).forEach {
        it.writeHeader(socket)
        it.writeBody(socket, 128)
      }
      socket.output.toByteArray()
    }

    fun close() {
      runCatching { server.close() }
      worker.join(1_000)
    }
  }


  private var ingest: FakeIngest? = null

  override fun startPeer() { ingest = FakeIngest() }
  override fun closePeer() { ingest?.close() }
  override val url get() = ingest!!.url
  override fun urlTagged(tag: String) = "$url?n=$tag"
  // nothing listens on port 1, so the TCP connect is refused
  override val unreachableUrl = "rtmp://127.0.0.1:1/app/stream"
  override val unreachableFailure = "Error configure stream"

  override fun client(checker: ConnectChecker): RtmpClient = RtmpClient(checker)
  override fun connect(client: RtmpClient, url: String) = client.connect(url)
  override fun retryConnect(client: RtmpClient, url: String) = client.connect(url, true)
  override fun stop(client: RtmpClient) = client.disconnect()
  override fun reconnect(client: RtmpClient, delayMs: Long) = client.reConnect(delayMs)
  override fun streaming(client: RtmpClient) = client.isStreaming
  override fun retryLaunches(client: RtmpClient) = client.retryLaunches.get()
  override fun onTeardown(client: RtmpClient, listener: (TeardownTrace) -> Unit) { client.teardownTrace = listener }
  override val senderField = "rtmpSender"
  override val socketField = "socket"
  override fun isOpen(socket: Any) = (socket as com.pedro.rtmp.utils.socket.RtmpSocket).isConnected()
}
