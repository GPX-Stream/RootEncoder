/*
 * GPX R92 — the functions the RTMP, SRT and WHIP clients hold in common stay the same text.
 */
package com.pedro.common

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * GPX R65, R81, R86 — `connect(url, isRetry)`, the public `disconnect()`, `reConnect(delay, backupUrl)` and
 * `connectFailed(gen)` are the same in the three clients, so a fix made in one and not the others fails here. Comments, indentation,
 * blank lines, annotations and default values are not compared. `disconnect(clear)` and `teardown` differ by protocol and
 * are not compared.
 */
class ClientDriftTest {

  private val clients = mapOf(
    "RtmpClient" to "../rtmp/src/main/java/com/pedro/rtmp/rtmp/RtmpClient.kt",
    "SrtClient" to "../srt/src/main/java/com/pedro/srt/srt/SrtClient.kt",
    "WhipClient" to "../whip/src/main/java/com/pedro/whip/WhipClient.kt",
  )

  private val shared = listOf(
    "fun connect(url: String?, isRetry: Boolean)",
    "fun disconnect()",
    "fun reConnect(delay: Long, backupUrl: String?)",
    "private fun connectFailed(gen: Long)",
  )

  private fun code(path: String): List<String> = File(path).readLines()
    .map { it.substringBefore("//").trim() }
    .filterNot { it.isEmpty() || it.startsWith("*") || it.startsWith("/*") }

  /** The lines of the function declared as [signature], up to the brace that closes it. */
  private fun function(lines: List<String>, signature: String): String {
    val normalised = lines.map { it.replace(" = false", "").replace(" = null", "") }
    val start = normalised.indexOf("$signature {")
    check(start >= 0) { "no function: $signature" }
    var depth = 0
    val body = normalised.drop(start)
    val end = body.indexOfFirst { line ->
      depth += line.count { it == '{' } - line.count { it == '}' }
      depth == 0
    }
    check(end >= 0) { "no end of function: $signature" }
    return body.take(end + 1).joinToString("\n")
  }

  @Test
  fun `the shared functions are the same in the three clients`() {
    val sources = clients.mapValues { code(it.value) }
    for (signature in shared) {
      val first = function(sources.getValue("RtmpClient"), signature)
      for ((client, lines) in sources) {
        assertEquals("$client differs from RtmpClient in $signature", first, function(lines, signature))
      }
    }
  }
}
