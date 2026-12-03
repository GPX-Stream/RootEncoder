package com.pedro.encoder.input.audio

import android.media.AudioRecord
import com.pedro.encoder.Frame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

/** GPX R76: a record is released even when its stop throws, and the throw still reaches the caller. */
class MicrophoneStopReleaseTest {

  private object NoData : GetMicrophoneData {
    override fun inputPCMData(frame: Frame) = Unit
  }

  private class FakeRecord(private val stopFault: RuntimeException? = null) : AudioRecord(0, 48_000, 0, 0, 0) {
    var stops = 0
    var releases = 0

    override fun stop() {
      stops++
      stopFault?.let { throw it }
    }

    override fun release() {
      releases++
    }
  }

  private class Manager(microphone: AudioRecord?, internal: AudioRecord? = null) : MicrophoneManager(NoData) {
    init {
      audioRecord = microphone
      audioRecordDevice = internal
    }

    val held: List<AudioRecord?> get() = listOf(audioRecord, audioRecordDevice)
  }

  @Test
  fun `a stop releases each record once and drops it`() {
    val microphone = FakeRecord()
    val internal = FakeRecord()
    val manager = Manager(microphone, internal)

    manager.stop()
    manager.stop()

    assertEquals(listOf(1, 1), listOf(microphone.releases, internal.releases))
    assertEquals(listOf(null, null), manager.held)
  }

  @Test
  fun `a microphone record whose stop throws is released and dropped`() {
    val fault = IllegalStateException("stop")
    val microphone = FakeRecord(fault)
    val manager = Manager(microphone)

    val thrown = assertThrows(IllegalStateException::class.java) { manager.stop() }

    assertSame(fault, thrown)
    assertEquals(1, microphone.releases)
    assertEquals(listOf(null, null), manager.held)
  }

  @Test
  fun `a throwing microphone record does not keep the internal record open`() {
    val microphone = FakeRecord(IllegalStateException("stop"))
    val internal = FakeRecord()
    val manager = Manager(microphone, internal)

    assertThrows(IllegalStateException::class.java) { manager.stop() }

    assertEquals(listOf(1, 1), listOf(internal.stops, internal.releases))
    assertEquals(listOf(null, null), manager.held)
  }

  @Test
  fun `an internal record whose stop throws is released and dropped`() {
    val internal = FakeRecord(IllegalStateException("stop"))
    val manager = Manager(null, internal)

    assertThrows(IllegalStateException::class.java) { manager.stop() }

    assertEquals(1, internal.releases)
    assertEquals(listOf(null, null), manager.held)
  }
}
