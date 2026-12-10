package com.pedro.library.transport

import android.media.MediaCodec
import android.util.Size
import com.pedro.common.AudioCodec
import com.pedro.common.VideoCodec
import com.pedro.common.socket.base.SocketType
import com.pedro.library.util.streamclient.StreamBaseClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import java.nio.ByteBuffer

/**
 * GPX R33 — covers TransportPrimer's replay order and buffer-independence invariants (see its KDoc), plus
 * SwitchableStream's routing of encoder output after a swap — all on fake StreamTransports,
 * so no Android runtime is needed.
 */
class TransportPrimerTest {

  /** Every abstract StreamBaseClient member, stubbed — nothing here is exercised by these tests. */
  private class FakeStreamBaseClient : StreamBaseClient() {
    override fun setAuthorization(user: String?, password: String?) {}
    override fun reTry(delay: Long, reason: String, backupUrl: String?): Boolean = false
    override fun setReTries(reTries: Int) {}
    override fun hasCongestion(percentUsed: Float): Boolean = false
    override fun setLogs(enabled: Boolean) {}
    override fun setCheckServerAlive(enabled: Boolean) {}
    override fun resizeCache(newSize: Int) {}
    override fun clearCache() {}
    override fun getCacheSize(): Int = 0
    override fun getItemsInCache(): Int = 0
    override fun getQueueBytesOut(): Long = 0
    override fun getSentAudioFrames(): Long = 0
    override fun getSentVideoFrames(): Long = 0
    override fun getBytesSend(): Long = 0
    override fun getDroppedAudioFrames(): Long = 0
    override fun getDroppedVideoFrames(): Long = 0
    override fun resetSentAudioFrames() {}
    override fun resetSentVideoFrames() {}
    override fun resetDroppedAudioFrames() {}
    override fun resetDroppedVideoFrames() {}
    override fun resetBytesSend() {}
    override fun setOnlyAudio(onlyAudio: Boolean) {}
    override fun setOnlyVideo(onlyVideo: Boolean) {}
    override fun setBitrateExponentialFactor(factor: Float) {}
    override fun getBitrateExponentialFactor(): Float = 1f
    override fun setSocketType(type: SocketType) {}
    override fun setSocketTimeout(timeout: Long) {}
    override fun setDelay(millis: Long) {}
  }

  private class FakeTransport : StreamTransport {
    val calls = mutableListOf<String>()
    var lastVideoInfo: Triple<ByteBuffer, ByteBuffer?, ByteBuffer?>? = null
    var lastAudioInfo: Pair<Int, Boolean>? = null
    var lastCodec: VideoCodec? = null

    override val streamClient: StreamBaseClient = FakeStreamBaseClient()

    override fun setVideoCodec(codec: VideoCodec) {
      calls += "codec"
      lastCodec = codec
    }

    override fun setAudioCodec(codec: AudioCodec) {
      calls += "audioCodec"
    }

    override fun setVideoInfo(sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) {
      calls += "videoInfo"
      lastVideoInfo = Triple(sps, pps, vps)
    }

    override fun setAudioInfo(sampleRate: Int, isStereo: Boolean) {
      calls += "audioInfo"
      lastAudioInfo = sampleRate to isStereo
    }

    override fun connect(endPoint: String, resolution: Size, fps: Int) {
      calls += "connect"
    }

    override fun disconnect() {
      calls += "disconnect"
    }

    override fun sendVideo(videoBuffer: ByteBuffer, info: MediaCodec.BufferInfo) {
      calls += "sendVideo"
    }

    override fun sendAudio(audioBuffer: ByteBuffer, info: MediaCodec.BufferInfo) {
      calls += "sendAudio"
    }
  }

  @Test
  fun `prime replays codec then video info then audio info`() {
    val transport = FakeTransport()
    val sps = ByteBuffer.wrap(byteArrayOf(1, 2, 3))
    val videoInfo = VideoInfoCache(sps, null, null)
    val audioInfo = AudioInfoCache(48000, true)

    TransportPrimer.prime(transport, VideoCodec.H265, videoInfo, audioInfo)

    assertEquals(listOf("codec", "videoInfo", "audioInfo"), transport.calls)
    assertEquals(VideoCodec.H265, transport.lastCodec)
    assertEquals(48000 to true, transport.lastAudioInfo)
  }

  @Test
  fun `two consecutive primes from one cache hand independent full-remaining buffers`() {
    val transport1 = FakeTransport()
    val transport2 = FakeTransport()
    val sps = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4, 5))
    val pps = ByteBuffer.wrap(byteArrayOf(6, 7, 8, 9))
    val vps = ByteBuffer.wrap(byteArrayOf(10, 11, 12))
    val cache = VideoInfoCache(sps, pps, vps)

    TransportPrimer.prime(transport1, null, cache, null)
    // Simulate the first transport draining the buffers it was handed, as a real client would.
    val (sps1, pps1, vps1) = transport1.lastVideoInfo!!
    listOf(sps1, pps1!!, vps1!!).forEach { it.get(ByteArray(it.remaining())) }

    TransportPrimer.prime(transport2, null, cache, null)

    // GPX patch — a client consumes all three parameter sets, so each needs its own duplicate.
    val (sps2, pps2, vps2) = transport2.lastVideoInfo!!
    assertEquals("SPS", 5, sps2.remaining())
    assertEquals("PPS", 4, pps2!!.remaining())
    assertEquals("VPS", 3, vps2!!.remaining())
    assertNotSame(sps1, sps2)
    assertNotSame(pps1, pps2)
    assertNotSame(vps1, vps2)
  }

  @Test
  fun `a null cache field primes nothing`() {
    val transport = FakeTransport()

    TransportPrimer.prime(transport, null, null, null)

    assertTrue(transport.calls.isEmpty())
  }

  // GPX patch — a real SwitchableStream does the routing. It is built without its constructor, as in
  // StreamBaseEncoderRecoveryTest, because StreamBase's constructor needs an Android runtime.
  private fun switchableStreamOn(transport: StreamTransport): SwitchableStream {
    val stream = Mockito.mock(SwitchableStream::class.java, Mockito.CALLS_REAL_METHODS)
    fun field(name: String) = SwitchableStream::class.java.getDeclaredField(name).apply { isAccessible = true }
    field("transport").set(stream, transport)
    // switchTransport hands the listener to the factory; its declared type is an anonymous class.
    field("listener").let { it.set(stream, Mockito.mock(it.type)) }
    return stream
  }

  private fun SwitchableStream.encoderOutput(method: String) {
    SwitchableStream::class.java
      .getDeclaredMethod(method, ByteBuffer::class.java, MediaCodec.BufferInfo::class.java)
      .apply { isAccessible = true }
      .invoke(this, ByteBuffer.allocate(1), MediaCodec.BufferInfo())
  }

  @Test
  fun `a discarded transport receives no sends after a swap`() {
    val first = FakeTransport()
    val second = FakeTransport()
    val stream = switchableStreamOn(first)
    stream.encoderOutput("getVideoDataImp")
    stream.encoderOutput("getAudioDataImp")
    assertEquals(listOf("sendVideo", "sendAudio"), first.calls)

    stream.switchTransport { second }
    stream.encoderOutput("getVideoDataImp")
    stream.encoderOutput("getAudioDataImp")

    assertEquals("the discarded transport", listOf("sendVideo", "sendAudio"), first.calls)
    assertEquals("the new transport", listOf("sendVideo", "sendAudio"), second.calls)
  }
}
