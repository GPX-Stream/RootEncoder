package com.pedro.common.base

import com.pedro.common.ConnectChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.Mockito
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** GPX R81 — the connect tag a callback reads ([ConnectTag]). */
class ConnectTagTest {

  @Test
  fun `withTag sets the tag for its block only and restores the one outside`() {
    assertNull(ConnectTag.current())
    ConnectTag.withTag("outer") {
      assertEquals("outer", ConnectTag.current())
      ConnectTag.withTag("inner") { assertEquals("inner", ConnectTag.current()) }
      assertEquals("outer", ConnectTag.current())
    }
    assertNull(ConnectTag.current())
  }

  @Test
  fun `withTag restores the outer tag when its block throws`() {
    ConnectTag.withTag("outer") {
      runCatching { ConnectTag.withTag("inner") { error("boom") } }
      assertEquals("outer", ConnectTag.current())
    }
  }

  @Test
  fun `a coroutine started with the element reads its tag on every thread it runs on`() = runBlocking {
    val seen = mutableListOf<Any?>()
    val job = CoroutineScope(Dispatchers.IO).launch(ConnectTag.element("A")) {
      seen += ConnectTag.current()
      withContext(Dispatchers.Default) { seen += ConnectTag.current() }
      launch { seen += ConnectTag.current() }.join()
    }
    job.join()
    assertEquals(listOf<Any?>("A", "A", "A"), seen)
    assertNull("the caller's thread is left untagged", ConnectTag.current())
  }

  @Test
  fun `a deferred connect keeps its tag until the stop ends`() {
    val gate = ConnectGate()
    gate.beginStop()
    gate.defer("url-1", "A")
    gate.defer("url-2", "B")
    var started: Pair<String?, Any?>? = null
    gate.endStop { url, tag -> started = url to tag }
    assertEquals("the latest deferred connect runs with its own tag", "url-2" to "B", started)
  }

  @Test
  fun `a stop drops the deferred connect's tag with its url`() {
    val gate = ConnectGate()
    gate.beginStop()
    gate.defer("url-1", "A")
    gate.beginStop()
    gate.endStop { _, _ -> error("the second stop dropped the deferred connect") }
    gate.defer("url-2", null)
    var started: Pair<String?, Any?>? = ("x" to "x")
    gate.endStop { url, tag -> started = url to tag }
    assertEquals("url-2" to null, started)
  }

  private class FailingSender(checker: ConnectChecker) : BaseSender(checker, "FailingSender") {
    override fun setVideoInfo(sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) {}
    override fun setAudioInfo(sampleRate: Int, isStereo: Boolean) {}
    override suspend fun onRun() {
      withContext(Dispatchers.Default) { connectChecker.onConnectionFailed("Error send packet") }
    }
    override suspend fun stopImp(clear: Boolean) {}
  }

  @Test
  fun `the send loop's failure carries the tag of the connect that started the sender`() = runBlocking {
    val failed = CountDownLatch(1)
    var tag: Any? = null
    val checker = Mockito.mock(ConnectChecker::class.java)
    Mockito.doAnswer {
      tag = ConnectTag.current()
      failed.countDown()
      null
    }.`when`(checker).onConnectionFailed(Mockito.anyString())
    val sender = FailingSender(checker)
    withContext(Dispatchers.IO + ConnectTag.element("A")) { sender.start() }
    assertEquals(true, failed.await(5, TimeUnit.SECONDS))
    assertEquals("A", tag)
    sender.stop()
  }
}
