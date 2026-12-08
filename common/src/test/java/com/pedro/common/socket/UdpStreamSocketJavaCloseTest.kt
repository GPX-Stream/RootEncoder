package com.pedro.common.socket

import com.pedro.common.socket.java.UdpStreamSocketJava
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * GPX R79 — closing must not wait for a read that is blocked on the same socket.
 */
class UdpStreamSocketJavaCloseTest {

    /**
     * The locking of Android's DatagramSocket, which a desktop JVM does not share: receive holds the
     * socket's monitor for the whole read, disconnect takes the same monitor, close takes neither.
     */
    private class AndroidLockingSocket : DatagramSocket() {
        val reading = CountDownLatch(1)
        val released = CountDownLatch(1)

        override fun receive(p: DatagramPacket) {
            synchronized(this) {
                reading.countDown()
                released.await()
            }
        }

        override fun disconnect() {
            synchronized(this) {}
        }

        override fun close() {
            released.countDown()
            super.close()
        }
    }

    @Test
    fun `close returns while a read is blocked`() {
        val android = AndroidLockingSocket()
        val subject = UdpStreamSocketJava("127.0.0.1", 9)
        UdpStreamSocketJava::class.java.getDeclaredField("socket").apply {
            isAccessible = true
            set(subject, android)
        }
        val reader = thread(isDaemon = true) { android.receive(DatagramPacket(ByteArray(1), 1)) }
        assertTrue(android.reading.await(5, TimeUnit.SECONDS))

        val closed = CountDownLatch(1)
        thread(isDaemon = true) {
            runBlocking { subject.close() }
            closed.countDown()
        }
        val returned = closed.await(5, TimeUnit.SECONDS)
        android.released.countDown()
        reader.join(5_000)
        assertTrue("close waited for the blocked read", returned)
      assertTrue("the socket was not closed", android.isClosed)
    }
}
