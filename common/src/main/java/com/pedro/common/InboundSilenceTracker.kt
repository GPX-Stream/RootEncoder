/*
 * Copyright (C) 2024 pedroSG94.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.pedro.common

/**
 * GPX R42, R95 — how long the server has gone without sending anything back, for the clients that judge a
 * link by it (SRT, WHIP).
 *
 * What the server sends back shows it is actually receiving, which an outbound byte counter cannot show: a
 * socket keeps accepting sends while the far end has stopped. SRT counts every packet read (ACK and KeepAlive
 * arrive sub-second at any latency, and reading them does not depend on ICMP). WHIP counts the server's media
 * plane RTCP, its receiver reports on the stream; STUN binding traffic is deliberately not counted, because it
 * proves only that the ICE session is held.
 *
 * The clock is [TimeUtils.getCurrentTimeMillis] (elapsed realtime, monotonic), so a wall-clock
 * adjustment on the device cannot fake or hide a silence. [nowMs] is a parameter only so tests
 * can drive time.
 */
class InboundSilenceTracker(private val nowMs: () -> Long = { TimeUtils.getCurrentTimeMillis() }) {

  /** When the last inbound media-plane packet arrived, or when the session started; null before. */
  @Volatile
  private var lastInboundMs: Long? = null

  /**
   * Starts the silence clock at session establishment, so an ingest that never sends anything
   * reads as growing silence from the moment media starts flowing rather than as "unknown" forever.
   */
  fun start() {
    lastInboundMs = nowMs()
  }

  /** Records one inbound packet. */
  fun onInbound() {
    lastInboundMs = nowMs()
  }

  /** Clears the clock when the session is torn down, so a retry cannot inherit a stale reading. */
  fun reset() {
    lastInboundMs = null
  }

  /** Milliseconds since the last inbound packet (or [start]), or -1 before [start]. */
  fun silenceMs(): Long = lastInboundMs?.let { nowMs() - it } ?: -1L
}
