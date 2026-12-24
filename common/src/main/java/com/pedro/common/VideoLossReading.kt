package com.pedro.common

/**
 * GPX R91 — the video loss a server reported on the current connection (gpxstream-app #1220).
 *
 * @param report counts the reports taken on this connection from 1, so a reader that samples can tell
 *   a new report from the one it saw before
 * @param lossFraction the share of video packets lost since the report before it, 0 to 1
 * @param ageMs how long ago it arrived
 */
data class VideoLossReading(val report: Long, val lossFraction: Float, val ageMs: Long)
