package com.pedro.common.base

/**
 * GPX R81 — says which connect a connect-checker callback is for ([CallbackTag]).
 *
 * A caller wraps its `connect()` (or `startStream`) in [withTag]. The client reads the tag on the
 * calling thread when the connect is admitted, keeps it with a connect deferred behind a stop, and
 * runs the connect job, its children and the sender it starts with the tag set. While a callback
 * for that connect runs, on whatever thread, [current] returns the tag; a callback a client posted
 * for an earlier connect still carries the earlier connect's tag when it is delivered after the
 * next one started.
 *
 * A retry (`connect(url, isRetry = true)`, `reConnect`) keeps the tag of the connect it retries.
 * GPX R86 — `onDisconnect` answers a stop, and carries the tag of the `disconnect()` call that
 * started it, read on the calling thread: a caller wraps its stop in [withTag] as it wraps a
 * connect. A stop made inside a connect's tag (a start that fails and stops its transport) carries
 * the connect's tag. A retry's own teardown raises no `onDisconnect`. A `connect()` or `disconnect()`
 * called untagged from inside a callback takes that callback's tag. `onNewBitrate` and
 * `onStreamingStats` are posted to the main looper by `BitrateManager` and `StreamingStatsMonitor`
 * and read null: they are measurements, not answers. The RTMP, SRT and WHIP clients carry tags; RTSP
 * and UDP do not, and their callbacks read null.
 *
 * Fork plan entries: R81, R86.
 */
object ConnectTag : CallbackTag()
