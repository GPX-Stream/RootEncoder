package com.pedro.library.transport

import com.pedro.common.ConnectChecker
import com.pedro.common.base.BaseSender
import com.pedro.library.util.streamclient.GenericStreamClient
import com.pedro.library.util.streamclient.StreamClientListener
import com.pedro.library.util.streamclient.WhipStreamClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GPX R33 — GenericTransport and WhipTransport both construct cleanly on the plain JVM under this module's
 * `isReturnDefaultValues = true` unit-test config (SwitchableStream itself cannot: StreamBase's
 * constructor reaches android.jar surfaces returnDefaultValues does not stub, per the mockk note
 * in gpxstream-app's libs.versions.toml — its routing and swap paths are covered by the app's
 * driver tests through the composite build plus the bench gate, not here).
 *
 * The transport constructors also set their protocol's canonical audio codec at construction
 * time (GenericTransport -> AAC on all four clients, WhipTransport -> OPUS) — the underlying
 * RootEncoder clients expose no getter for the codec they were handed, so what these tests can
 * assert is that construction (which reaches that setAudioCodec call) completes without
 * throwing, not the codec value itself.
 */
class TransportConstructionTest {

  private val checker = object : ConnectChecker {
    override fun onConnectionStarted(url: String) {}
    override fun onConnectionSuccess() {}
    override fun onConnectionFailed(reason: String) {}
    override fun onDisconnect() {}
    override fun onAuthError() {}
    override fun onAuthSuccess() {}
  }
  private val listener = object : StreamClientListener {
    override fun onRequestKeyframe() {}
  }

  private fun privateField(target: Any, type: Class<*>, name: String): Any? =
    type.getDeclaredField(name).apply { isAccessible = true }.get(target)

  // GPX R72 — runs the keyframe request the client's sender holds, as its start() would
  @Suppress("UNCHECKED_CAST")
  private fun runSenderKeyframeRequest(transport: Any, clientField: String, senderField: String) {
    val client = privateField(transport, transport.javaClass, clientField)!!
    val sender = privateField(client, client.javaClass, senderField)!!
    val request = privateField(sender, BaseSender::class.java, "keyframeRequest") as (() -> Unit)?
    request!!.invoke()
  }

  @Test
  fun `the SRT, RTMP and WHIP senders ask the listener for a keyframe`() {
    var requests = 0
    val counting = object : StreamClientListener {
      override fun onRequestKeyframe() {
        requests++
      }
    }
    val generic = GenericTransport(checker, counting)
    runSenderKeyframeRequest(generic, "srtClient", "srtSender")
    assertEquals(1, requests)
    runSenderKeyframeRequest(generic, "rtmpClient", "rtmpSender")
    assertEquals(2, requests)
    runSenderKeyframeRequest(WhipTransport(checker, counting), "whipClient", "whipSender")
    assertEquals(3, requests)
  }

  @Test
  fun `GenericTransport constructs with a GenericStreamClient and the AAC init does not throw`() {
    val transport: StreamTransport = GenericTransport(checker, listener)
    assertNotNull(transport.streamClient)
    assertTrue(transport.streamClient is GenericStreamClient)
  }

  @Test
  fun `WhipTransport constructs with one stable WhipStreamClient and the OPUS init does not throw`() {
    val transport: StreamTransport = WhipTransport(checker, listener)
    assertTrue(transport.streamClient is WhipStreamClient)
    // Stable identity across repeated reads — the fix over WhipStream.getStreamClient(), which
    // built a fresh wrapper on every call.
    assertTrue(transport.streamClient === transport.streamClient)
  }
}
