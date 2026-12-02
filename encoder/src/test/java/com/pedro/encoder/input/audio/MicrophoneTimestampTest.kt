package com.pedro.encoder.input.audio

import android.media.AudioRecord
import android.media.AudioTimestamp
import com.pedro.encoder.Frame
import com.pedro.encoder.input.sources.audio.MicrophoneSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * GPX R73: the accessor for the live record's timestamp adds no behaviour of its own. It answers the
 * platform's value, answers "invalid operation" with no record, and lets a throw through.
 */
class MicrophoneTimestampTest {

  private object NoData : GetMicrophoneData {
    override fun inputPCMData(frame: Frame) = Unit
  }

  private class FakeRecord(private val answer: () -> Int) : AudioRecord(0, 48_000, 0, 0, 0) {
    var asked: AudioTimestamp? = null
    var base: Int? = null

    override fun getTimestamp(outTimestamp: AudioTimestamp, timebase: Int): Int {
      asked = outTimestamp
      base = timebase
      return answer()
    }
  }

  private class Manager(record: AudioRecord?) : MicrophoneManager(NoData) {
    init {
      audioRecord = record
    }
  }

  @Test
  fun `no record answers invalid operation`() {
    assertEquals(AudioRecord.ERROR_INVALID_OPERATION, Manager(null).getTimestamp(AudioTimestamp(), 1))
  }

  @Test
  fun `a source with no record answers invalid operation`() {
    assertEquals(AudioRecord.ERROR_INVALID_OPERATION, MicrophoneSource().getTimestamp(AudioTimestamp(), 1))
  }

  @Test
  fun `a source forwards to its microphone's record`() {
    val source = MicrophoneSource()
    val manager = MicrophoneSource::class.java.getDeclaredField("microphone")
      .apply { isAccessible = true }.get(source) as MicrophoneManager
    val record = FakeRecord { AudioRecord.ERROR_BAD_VALUE }
    MicrophoneManager::class.java.getDeclaredField("audioRecord")
      .apply { isAccessible = true }.set(manager, record)
    val timestamp = AudioTimestamp()

    assertEquals(AudioRecord.ERROR_BAD_VALUE, source.getTimestamp(timestamp, 1))
    assertSame(timestamp, record.asked)
  }

  @Test
  fun `the record gets the same object and timebase and its answer comes back`() {
    for (answer in listOf(AudioRecord.SUCCESS, AudioRecord.ERROR_BAD_VALUE)) {
      val record = FakeRecord { answer }
      val timestamp = AudioTimestamp()

      val result = Manager(record).getTimestamp(timestamp, 1)

      assertEquals(answer, result)
      assertSame(timestamp, record.asked)
      assertEquals(1, record.base)
    }
  }

  @Test
  fun `a throwing record reaches the caller`() {
    val fault = IllegalStateException("released")
    val manager = Manager(FakeRecord { throw fault })

    val thrown = assertThrows(IllegalStateException::class.java) { manager.getTimestamp(AudioTimestamp(), 1) }

    assertSame(fault, thrown)
  }

  @Test
  fun `neither accessor takes the lock a stop holds while it waits for the capture thread`() {
    val methods = listOf(MicrophoneManager::class.java, MicrophoneSource::class.java)
      .map { type -> type.getMethod("getTimestamp", AudioTimestamp::class.java, Int::class.javaPrimitiveType) }

    methods.forEach { assertFalse(it.toString(), Modifier.isSynchronized(it.modifiers)) }
  }
}
