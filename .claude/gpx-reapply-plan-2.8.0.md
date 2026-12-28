# GPX fork re-apply onto upstream 2.8.0+ (branch `gpx-2.8`)

Base: `origin/master` @ `9a9ca124f` (pedroSG94 master, 2026-07-30).
Superseded branch: `gpx-master` @ `0802b1120` (base was `49421b686`, 2026-07-20).
Target tag when green: `2.8.0-gpx1`.

40 commits on the old branch collapse to the 14 work items below. Apply top to bottom —
later items depend on earlier ones.

## Checklist

- [x] R1 — CodecUtil `isCBRModeSupported` null guard (debug logs and the copy-paste bug excluded) — `62d7009e8`
- [x] R2 — VideoEncoder forced-VBR bitrate mode + `setTryForceVBRBitrateMode` — `3751dc648`
- [x] R3 — VideoEncoder prepend SPS/PPS to IDR frames (seekable VOD) — `3751dc648`
- [x] R3b — VideoEncoderHelper hvcC csd-0 parsing + start-code ordering bounds check (found during R2; was not in the original item list) — `90b3fc502`
- [x] R4 — StreamBase keyframe on `startStream()` and on `startRecord()` — `cd89bb86b`
- [x] R5 — `takePhoto(width, height, callback)` overload (GlInterface, GlStreamInterface, OpenGlView) — `614488cd2`
- [x] R6 — FlvMuxerRecordController AVCC SPS/PPS fallback — `f594eef93`
- [x] R7 — SRT inbound-silence reading `getInboundSilenceMs` (the 5.5 s dead-link check it began with was removed by R60) — `a7bbe6a63`
- [x] R8 — SRT handshake retransmit with backoff — `a7bbe6a63`
- [x] R9 — Encoder continuous timestamps across stop/start — `c47012f52` (BaseEncoder, VideoEncoder), `68b6a0a6c` (AudioEncoder)
- [x] R10 — Log-noise reduction (ImageStreamObject, SurfaceManager, BaseEncoder cold start) — `5b3d78c6b`; the BaseEncoder part is the `codecStarted` flush gate in `c47012f52`
- [x] R11 — Stream-only overlay plane + live force-render toggle (slate) — `10d264057`
- [x] R12 — Writer-side byte counter, rollover push, visible write errors — `6794feb0a`
- [x] R13 — RtmpSender guard against an incomplete H265/H264 parameter set — `dabdccb17`
- [x] R14 — WHIP/Millicast stack — `9385e391d` (part 1), `9283f343b` (part 2). Smaller than the old commit titles suggest; see the correction below.
- [x] R15 — `warmSources()` seam on StreamBase — `cd89bb86b`
- [x] R16 — `stop()` GL cleanup race fix — `12f5afaaf`
- [x] R16b — GenericStream unsupported-protocol message includes the endpoint — part of `9283f343b`
- [x] R17 — Zero B-frames request with vendor-rejection fallback — `383d55dfa`
- [x] R18 — Per-encoder profile/level + negotiated-format seam — `383d55dfa` (VideoEncoder half; the StreamBase `prepareVideo` parameters are still open)
- [x] R19 — Record codec applied coherently on a prepared encoder (redesign, see below) — `f0ae47678`
- [x] R20 — Build green (`gradlew assembleDebug` plus `test` across all modules)
- [x] R21 — Tag `2.8.0-gpx1`, push branch and tag — `1773819bb`
- [x] R22 — Record the two-line branch policy in this repo and in `gpxstream-app/CLAUDE.md` — `1773819bb`

## After the re-apply

The items above are the 2.7.5-to-2.8.0 migration. Work added to `gpx-2.8` afterwards continues
the same numbering, so a `GPX R<N>` marker in the source and an entry here name the same change.
The marker convention is in `.claude/gpx-branch-policy.md`.

- [x] R23 — Bounded camera open in `Camera2ApiManager` (for `gpxstream-app` S3): a wait with a
      time limit in place of `semaphore.acquireUninterruptibly()`, which parked the calling thread
      for good when a camera never reported itself open. Three things ride with it — the post-wait
      tail is skipped when the attempt is abandoned (it set `isRunning` and reported a camera
      change for a camera that never opened), a generation token lets a late callback recognise
      itself as stale and close its own camera rather than the legitimate one that replaced it,
      and one latch per attempt replaces the shared semaphore that leaked a permit whenever a
      camera opened and later disconnected.
- [x] R25 — Frame-rate ranges asked of a **named camera** rather than of a facing
      (`gpxstream-app` S3). `Facing` has two values and Android has three: an external camera — a
      capture card, a USB camera — reports `LENS_FACING_EXTERNAL`, which this class squeezes into
      front-or-back in three places and gets three different answers (`openCameraId`'s tail says
      BACK, `getFacingByCameraId` says FRONT, `getCameraIdForFacing` matches neither and falls
      through to the first id). So `adaptFpsRange` resolved a facing back to an id and always
      landed on the built-in sensor: every external input had its capture request's frame-rate
      range negotiated from the phone's own camera. Adds a `getSupportedFps(size, cameraId)`
      overload, points `adaptFpsRange` at it, and removes the hardcoded `cameraId == "1"` guess in
      `adaptFpsRangeDynamic` that worked around the same thing. Authorised as a deliberate second
      S3 fork change (Andy, 2026-08-03).
- [x] R26 — Merge upstream `pedro/master` @ `58af3fb1b` (10 commits past the `9a9ca124f` base).
      Carries no new GPX code, so it adds no `GPX R26` marker; the one hand-resolved line keeps its
      existing `GPX patch` marker in `SrtClient.kt`. What arrives:
      - **A buffer pool on both the send and record paths** (`6561adfec`, `0cf2ec988`). Encoded
        frames were copied into a freshly allocated array each time; those arrays are now recycled.
        Upstream measured roughly 750 KB/s of short-lived allocation at 6 Mbps. `BaseSender.queue`
        became private and `sendMediaFrame` changed signature — every call site is upstream's own,
        the fork adds none.
      - **A source fallback in `changeVideoSource`/`changeAudioSource`** (`ec949a59c`). Unreachable
        from `gpxstream-app`, which drives `Camera2ApiManager` directly and never calls either
        method (S3 design decision 3).
      - **`UrlParser` rewritten** (`3e0819a92`, `e00bcada9`) — query split off before `URI` parsing,
        raw rather than decoded paths. Verified output-identical to the old parser for the real
        Millicast SRT, RTMP and WHIP endpoints.
      - **An autofocus fix** (`c1a5bad0e`). Lands in `Camera2ApiManager.kt` alongside R23 and R25
        but inside `enableAutoFocus`/`disableAutoFocus`, which nothing calls internally and
        `gpxstream-app` never calls.

      One textual conflict, on the `SrtClient.kt` streamid line, resolved in favour of the GPX
      patch — upstream's own fix drops the Millicast token. The reason is recorded at that line.
- [x] R27 — Merge upstream `pedro/master` @ `02b8e9cce` (18 commits, 14 of them non-merge, past the
      `58af3fb1b` R26 base). Carries no new GPX code and adds no `GPX R27` marker. What arrives:
      - **Per-second streaming statistics** (`beabe65f7`, `fa94f2450`, `412ef4321`, `8aa5d20bf`,
        `575302c18`, `a3937a883`, `0c3ce57c7`, `ce56cb794`). `BitrateChecker` gains a default
        `onStreamingStats(StreamingStatsReport)`; a new `StreamingStatsMonitor` classifies the send
        queue's byte trend over a three-sample window as `SUFFICIENT` / `INSUFFICIENT` / `UNKNOWN`
        and reports a queue-congestion percentage. `BaseSender.start()` became `suspend` and
        cancels-and-joins any previous send job before starting. `hasCongestion` is re-expressed
        through the same percentage and keeps its old meaning. `gpxstream-app` implements
        `ConnectChecker` but overrides none of this, and the callback is a default method, so the
        app compiles and behaves unchanged; the visible cost is one no-op main-thread post per
        second per stream.
      - **An encoder crash-recovery budget** (`d27a7d2f8`). `BaseEncoder` now allows at most three
        resets in a 30-second window and stops the encoder rather than looping; `codec` and
        `executorService` became `volatile`; the API-below-23 read loop hands recovery to its own
        thread; `getDataFromEncoder` null-checks the codec. The new "stop instead of reset" branch
        runs on the codec callback thread, but so did the pre-existing `reset()` branch — which
        also calls `stop(false)` — so it is the same shape the fork already guards against in
        `releaseCallbackThread`, not a new hazard.
      - **Color-format selection prefers YUV420PLANAR** (`d27a7d2f8`) over whichever format the
        vendor happens to list first. Reached only when `formatVideoEncoder` is `YUV420Dynamical`;
        `gpxstream-app` encodes from a GL surface and never sets that, so this is unreachable here.
      - **Camera2 white-balance lock and tap-to-meter** (`af42307cc`, `402b08c57`, `06ff1138b`,
        `daaeae0eb`). New AWB-lock and tap-to-meter AE/AWB entry points, metering regions cleared
        to a zero-size `METERING_WEIGHT_DONT_CARE` rect before an auto mode is re-applied, and
        `closeCamera` resets the two lock flags. Purely additive; the app calls none of it.
      - **ktor 3.5.2** (`27ec9a918`).

      Six conflicts, every one resolved by keeping the GPX change and taking upstream's beside it.
      Three of them (`GenericStreamClient`, `SrtStreamClient`, `StreamBaseClient`) are pure
      adjacency — R7's `getInboundSilenceMs` and upstream's `getQueueBytesOut` were added at the
      same line. `Camera2ApiManager` is the same story: R23's generation bump and upstream's lock
      resets both sit at the top of `closeCamera`, and the generation bump stays first because it
      must precede the teardown. The two substantive ones are in `BaseEncoder.start(long)`, where
      R9's conditional timestamp baseline now sits above upstream's three reset-budget
      initialisers, and in the field block, where R19's `volatile prepared` sits beside upstream's
      two new counters.

      **One GPX line dropped in favour of upstream's:** `AudioEncoder.start(boolean)` no longer
      carries `shouldReset = resetTs`. Upstream deleted that line from both `AudioEncoder` and
      `VideoEncoder` and moved the assignment into `BaseEncoder.start(long)`, because with a reset
      budget a `restart()` must not quietly clear the flag. The line was never a GPX change — R9
      only added the `forceContinuousTs` guard on the `tsBuffer` reset immediately above it — so
      nothing of ours is lost. The `VideoEncoder` half merged with no conflict at all.
- [x] R28 — Per-encoder re-prepare (`gpxstream-app` S8 gate, F2, Andy 2026-08-12; ships as
      `2.8.0-gpx2`). `prepareVideo` refuses unless stream, record and preview are all stopped, so
      a stream-side parameter change while a recording rolls would force the recording down —
      which the consumer's R-STR-12 forbids. Adds two scoped re-prepares to `StreamBase`, each
      rebuilding one video encoder while the other encoder, the sources and the muxer keep
      running: `applyVideoStreamConfig` (stream stopped, recording may roll) and
      `applyVideoRecConfig` (record stopped, stream may roll — the full-parameter generalization
      of R19's `applyVideoRecCodec`, same claim-and-label discipline). Fps and rotation stay
      full-rebuild-only (shared-engine facts); the shared video source is not re-inited, so a
      size above the capture upscales until the next full rebuild. The concurrent-hardware-
      encoder risk on the restart path is the consumer's bench gate.
- [x] R29 — Bounded muxer join in `AsyncBaseRecordController.stopRecord` (`gpxstream-app` S8
      post-merge review, F1/CRITICAL; ships in the `2.8.0-gpx3` line). The `runBlocking { muxerJob?.join() }`
      never returns if the muxer coroutine is parked in a non-cancellable disk write (a wedged or
      full card) — `cancel()` cannot interrupt it. `StreamBase.release()` calls `stopRecord()` from
      the engine thread, so a permanently-parked join takes the whole stream down with the recording,
      the exact R-STR-12 outcome the consumer's record lane exists to prevent. Bounds the join with
      `withTimeoutOrNull(STOP_JOIN_TIMEOUT_MS = 3_000L)`; on timeout the already-cancelled job is
      abandoned (a straggler on `Dispatchers.IO` frees itself when the stuck write errors), the
      stalled file is lost regardless, and the caller survives. Self-contained; no other file touched.
- [x] R30 — Lifecycle mutual exclusion in `StreamBase` (`gpxstream-app` S8 post-merge review,
      F2/HIGH; ships in the `2.8.0-gpx3` line). With the consumer's tier flip, two threads drive the
      shared source/encoder lifecycle — the engine thread (`startStream`/`stopStream`,
      `applyVideoStreamConfig`/`applyVideoRecConfig`, `prepareEncoders`, `release`) and the record
      lane (`startRecord`/`stopRecord`). Those methods are plain volatile check-then-act built for
      one driving thread, so a concurrent pair could double-start an encoder (`startSources` racing
      itself → `videoEncoder.start()` twice → IllegalStateException) or reconfigure a MediaCodec
      under a starting stream (an uncatchable native crash). Adds one reentrant monitor
      (`lifecycleLock`) guarding the source/encoder mutations: `startSources`, `stopSources`,
      `stopSourcesImp`, `prepareEncoders`, `applyVideoStreamConfig`, `applyVideoRecConfig`.
      **Deliberately NOT held across the muxer join** (`recordController.stopRecord()` in
      `stopRecord`/`release`): a lock held across that join would let a record lane parked in a
      non-cancellable write (R29's case) block the engine thread that wants the lock — so only the
      source/encoder sub-methods those paths call *after* the join take it, never the join itself.
      A single reentrant monitor has no lock-ordering cycle and is never held across the join, so it
      cannot deadlock. The concurrent-hardware behaviour is the consumer's bench gate.
      **Adversarial-review follow-up (F2 lens):** locking only the six sub-methods left the
      `stopRecord`/`stopStream` *tails* racing — `if (!isStreaming) { stopSources(); prepareEncoders() }`
      is check-then-act, so the engine thread's `startStream` could set `isStreaming` and start the
      sources between the record lane's read and its `stopSources()`, tearing a live stream's sources
      down. Fixed: each tail is now one `synchronized(lifecycleLock)` block (it runs *after* the join,
      so it still wraps no join), and `isStreaming` is `@Volatile` (read cross-lane). Known residual
      (review MED, generic-fork surface unused here): on a bounded-join timeout `stopRecordImp()`
      still runs against possibly-wedged storage — survivable for this app (MPEG-TS close throws into
      a caught path, RecordCapture installs a fresh controller per start), tracked on #15.
### Per-item outcome under the take-theirs ruling (Andy, 2026-08-04)

The ruling: where upstream has improved the library so one of our patches is no longer necessary,
drop ours and take theirs — but only where no functionality is lost. Every item R1–R26 was checked
against the nine files this sync touches that also carry a `GPX` marker.

**Nothing retires, and nothing narrows.** Upstream's three areas of work this round — send-queue
statistics, an encoder reset budget, and camera white-balance controls — do not overlap any GPX
patch, so every item is *keep and re-apply*. What was checked, and why each stayed:

| Item | Nearest upstream work this sync | Why it stays |
|---|---|---|
| R7 SRT inbound-silence | `StreamingStatsMonitor`'s `INSUFFICIENT` verdict | A different fault. R7 reports the link *dead* — a UDP blackhole where `sendto` keeps succeeding and nothing comes back — and fails the connection. Upstream's verdict is advisory and reads the *send queue*, which also grows on a merely congested but healthy link. |
| R12 writer-side byte counter | `getQueueBytesOut`, `totalBytesOut` | Different path. R12 counts bytes reaching the *recording file* through the muxer and makes a write failure visible; upstream counts bytes queued on the *send* path. `Mpeg2TsMuxerRecordController` and `AsyncBaseRecordController` are untouched this sync. |
| R9 continuous timestamps | `BaseEncoder.start(long)` rework | Upstream still rebases `presentTimeUs` to the supplied value on every start. No equivalent. |
| R10 `codecStarted` flush gate | `stop()` rework | Upstream's `stop()` still flushes on `codec != null` alone, so a Configured-but-never-Executing codec still logs and throws. No equivalent. |
| R19 `volatile prepared` / `isPrepared()` | `volatile codec`, `volatile executorService` | Upstream made two neighbouring fields volatile but not `prepared`, and its new budget-exhausted branch writes `prepared` from the callback thread — which strengthens the original reason rather than removing it. |
| `GPX patch` — `releaseCallbackThread` | `stop()` awaits executor termination | Upstream still never nulls `handlerThread` and still has no way to retire the thread outside the full `stop()` path, which is what `VideoEncoder`'s configure-retry needs. |
| R23 bounded camera open, R25 named-camera fps | `Camera2ApiManager` AWB lock, tap-to-meter | Upstream's camera work is in the AE/AWB request builders and `closeCamera`. `openCameraId`, `adaptFpsRange` and `getSupportedFps` are untouched. |
| R1–R6, R8, R11, R13–R18, R26 | — | Their files are not in this sync's 28 changed files at all. |

Marker check: the `GPX` marker inventory is byte-identical before and after the merge — 24 distinct
tags, same counts — so no patch was silently dropped by an auto-resolved hunk.
- [x] R31 — Merge upstream `pedro/master` @ `300d99fe1` (23 commits, 17 of them non-merge, past the
      `02b8e9cce` R27 base). Carries no new GPX code and adds no `GPX R31` marker. What arrives:
      - **The surface-PTS rebase** (`52b7d145f`). In SURFACE mode `checkBuffer` rebased every video
        frame on the PTS of the encoder's own first output, while the audio encoder rebases on the
        shared `presentTimeUs` origin — so camera-open and GL warm-up time became a constant offset
        with video ahead of audio (measured upstream at ~470 ms). The new `rebaseSurfacePts` rebases
        on the shared origin when the surface clock matches it. This is our exact configuration
        (GL-surface video plus microphone audio), so it is the headline reason to take this sync.
      - **The GL timestamp rework** (`a21ccf515`, `f1693b3e4`, `4caaf7dff`, `911fc2366`). A new
        `GlTimestamp` anchors surface-texture timestamps to the shared `TimeUtils` clock and clamps
        per-frame drift; `draw()` takes a clock timestamp read under a monitor when the frame is
        queued, and the fps-limit decision moved onto that timestamp.
      - **A timestamp-based `FpsLimiter`** (`6b100ee97`, plus `cc2d82e07` for Camera1). Rewritten
        from wall-clock ratios to nanosecond frame intervals judged against the frame's own
        timestamp. `VideoEncoder.getInputFrame` and both GL views now pass the timestamp in; the
        old `setFrameStartTs`/`getSleepTime` pair is gone and nothing of ours called it.
      - **CodecUtil capabilities hardening** (`15f5a40bd`). A null-safe `getCapabilities` helper
        (catches the vendor exception and logs) now guards every `getCapabilitiesForType` call, and
        `isCBRModeSupported` checks both the capabilities and the encoder-capabilities for null.
        **This retires R1** — see the per-item table below.
      - **SRT control packets without a body** (`14662a67d`). `Ack2`, `CongestionWarning`,
        `KeepAlive`, `Shutdown` and `DropReq` now parse an empty body safely instead of the read
        loop failing the stream. Orthogonal to R7/R8, which live in the handshake and silence paths.
      - **The rotated-resolution announce** (`ddfac19c8`). `getVideoResolution()` swaps width and
        height when rotation is 90/270 so portrait streams are announced portrait. This app streams
        landscape (rotation 0), so no behavioural change here.
      - **A record-controller test seam** (`0784cf329`). `onFrameRecycled()`, called after the
        buffer returns to the pool; default no-op. Sits beside R12/R29 without touching them.
      - **Sources this app does not use** (`fbe833bdd` CameraX stop and file-source loop,
        `2b4e1ea79` BitmapSource sleep), and housekeeping: media3-inspector 1.11.0, sample-app
        drawables moved into `app/`, a workflow-dispatch CI trigger, an `SrtSenderTest` timeout fix.

      Three conflicts. `CodecUtil.isCBRModeSupported` resolved by taking upstream whole (the R1
      retirement). `VideoEncoder` is pure adjacency — R18's `logNegotiatedFormat` helpers and
      upstream's new `rebaseSurfacePts` were inserted at the same point; both kept. In
      `GlStreamInterface`, R16's pending-release wait and upstream's `glTimestamp.reset()` both
      open `start()` (kept both, R16 first, since the reset must not run while the old release is
      still tearing down), and upstream inlined a new timestamped force-render callback where R11
      keeps a shared one — kept R11's shared-callback shape and moved its body to upstream's
      timestamped form, so `start()` and the live toggle stay on one implementation.

      **Per-item outcome under the take-theirs ruling (Andy, 2026-08-04): R1 retires.** Upstream's
      `isCBRModeSupported` now returns false on a null `getEncoderCapabilities()` — behaviourally
      identical to R1 — and adds an exception guard R1 did not have, so upstream is a superset and
      nothing is lost. Every other item stays:

      | Item | Nearest upstream work this sync | Why it stays |
      |---|---|---|
      | R9 continuous timestamps | `rebaseSurfacePts` re-anchoring | Composes rather than collides: the rebase re-anchors only when `firstTimestamp == 0`, which is exactly the reset R9's `forceContinuousTs` suppresses across a restart. Upstream still has no continuity option. |
      | R16 GL teardown wait, R11 overlay + force-render, R5 photo size | The GL timestamp rework | Upstream's work is in the draw/timestamp path; `pendingRelease`, the overlay plane and the photo size are untouched outside the two resolved conflicts. |
      | R7/R8 SRT dead-link + handshake retransmit | Bodyless control packets | Different layer: upstream fixes packet parsing in the read loop; R7/R8 live in the handshake retransmit and inbound-silence accounting, untouched. |
      | R12 byte counter, R29 bounded join | `onFrameRecycled` test seam | Additive hook beside them; the join and the counter are untouched. |
      | R23/R25 Camera2 open + fps ranges | `cc2d82e07` Camera1 fps | Upstream's camera change is Camera1-only; `Camera2ApiManager` is not in this sync's changed files. |
      | R2–R4, R6, R10, R13–R15, R17–R19, R28, R30, `GPX patch` items | — | Their code is not touched by this sync's changed files, or (R18, StreamBase) only by the resolved adjacency conflicts above. |

      Marker check: the inventory differs from pre-merge by exactly the R1 marker (deliberately
      removed with its patch) and R11's marker comment extended to note the new callback body —
      142 marker lines against 143, nothing silently dropped.
- [x] R32 — Encoded-frame timing seam, ported from Anton's `teaky-frame-timing` branch
      (`52926292d`, authored on the frozen 2.7.5 line; the branch stays put, only the change
      moves — authorized by Andy, 2026-08-19). **Superseded 2026-09-12:** `gpxnative-ai` (the
      2.7.5 line's only consumer) retired, and `teaky-frame-timing`/`gpx-master` were deleted —
      see `.claude/gpx-branch-policy.md`'s "Retired lines". This entry's own port to `gpx-2.8`
      is unaffected; only the source branch's continued existence is what changed. Purely
      additive diagnostics:
      `StreamBase.setStreamVideoFrameTimingListener` observes each non-config encoded stream-video
      frame with its encoded PTS, its raw Surface/EGL timestamp, and the delivery instant
      (`StreamVideoFrameTiming`), so camera-to-encoded pipeline latency is measurable without wall
      clock. A no-op unless a listener is set; the listener call is exception-isolated so a
      diagnostic cannot break encoding. The raw-timestamp capture in `VideoEncoder.checkBuffer`
      sits deliberately *above* R31's `rebaseSurfacePts`, preserving the "unre-based" meaning now
      that upstream rewrites the PTS in place. Cherry-picked clean; markers normalized to
      `GPX R32`.
- [x] R33 — Swappable network transport (`gpxstream-app` issue #110, PART 2: a protocol change
      RTMP<->WHIP<->SRT becomes publisher-only, no longer a full quiesce that stops a rolling
      recording). Before this, `StreamBaseFactory` picked a whole different `StreamBase`
      subclass per protocol (`WhipStream` for WHIP, `GenericStream` otherwise), and `StreamBase`
      owns `videoEncoder`, `videoEncoderRecord`, `audioEncoder` and `recordController` as
      private per-instance fields, so a protocol change threw the whole object away and rebuilt
      the recording path too, unconditionally. New package
      `library/src/main/java/com/pedro/library/transport/`:
      - `StreamTransport` — the network-transport interface GenericStream/WhipStream's protocol
        clients sat behind implicitly. `connect()` carries `resolution: Size, fps: Int` because
        `GenericStream.startStreamImp`'s RTMP branch reads `StreamBase`'s protected
        `getVideoResolution()`/`getVideoFps()`, unreachable from a delegate held outside
        `StreamBase`.
      - `GenericTransport` / `WhipTransport` — mechanical ports of `GenericStream`'s and
        `WhipStream`'s bodies (same four clients, same `ClientType` state machine, same R16b
        failure text; one stable `WhipStreamClient` per instance rather than
        `WhipStream.getStreamClient()`'s per-call rebuild). Each sets its protocol's canonical
        audio codec at construction — `GenericTransport` -> AAC on all four clients,
        `WhipTransport` -> OPUS — deterministically, mirroring `WhipStream`'s own
        constructor-time `setAudioCodec(OPUS)`.
      - `SwitchableStream` — the new `StreamBase` subclass that replaces both `GenericStream` and
        `WhipStream` as the app's implementation. Holds one `@Volatile` `StreamTransport`
        delegate; `switchTransport(factory)` throws while streaming (the caller quiesces the
        publisher first, same shape as `applyVideoStreamConfig`'s caller-quiesces contract),
        builds the next transport, primes it via `TransportPrimer` with whatever
        codec/video-info/audio-info the discarded transport last carried, then swaps the
        reference. Zero edits to `StreamBase.kt`.
      - `TransportPrimer` — the replay extracted as a pure function (codec, then video info,
        then audio info — cold-start order) so it is unit-testable without an Android runtime.
        Each prime duplicates its cached buffers fresh, so two swaps before either encoder
        produces new info each get an independently positioned, fully-remaining buffer rather
        than one a previous prime already drained.
      - **The one omission no build catches:** `SwitchableStream` owns a single
        `StreamClientListener` (`onRequestKeyframe` -> `requestKeyframe()`) and passes it to
        every transport factory, both at construction and on every swap — a transport built with
        its own throwaway listener would silently lose retry-driven keyframe requests, with
        nothing failing loudly.
      - **Audio-codec priming is deliberately NOT replayed** across a swap — each transport sets
        its own canonical codec at construction, and priming one transport's choice onto another
        would fight that. Stated in both `TransportPrimer`'s and `SwitchableStream`'s KDoc.
      - **Deviation from the reviewed app-side design doc:** `SwitchableStream`'s constructor
        drops the `connectChecker` parameter the design specified — `GenericStream`/`WhipStream`
        needed it because they built their clients inline in the constructor body;
        `SwitchableStream` never builds a client directly, so the parameter would sit unused
        (every transport factory, including the one passed to `switchTransport`, already closes
        over whatever `ConnectChecker` it needs). Recorded here since it was reviewer-approved
        structure being deliberately simplified during the build, not silently changed.
      - Coverage: `TransportPrimer`'s replay order, the two-swap independent-buffer invariant,
        the null-cache no-op case, and a discarded-transport post-disconnect contract are unit
        tests on a fake `StreamTransport` (`TransportPrimerTest`). `GenericTransport` and
        `WhipTransport` both construct on the plain JVM under this module's
        `isReturnDefaultValues = true` unit-test config — confirmed, not assumed
        (`TransportConstructionTest`); the underlying RootEncoder clients expose no getter for
        the codec they were handed, so what is asserted is that construction (which reaches the
        canonical-codec `setAudioCodec` call) does not throw, not the codec value itself.
        `SwitchableStream` itself cannot construct on the plain JVM — `StreamBase`'s constructor
        reaches `android.jar` surfaces `isReturnDefaultValues` does not stub (the same fact
        `gpxstream-app`'s `libs.versions.toml` mockk note already carries) — so its
        delegate-routing and swap paths are covered by the consumer's driver tests through the
        composite build, plus the bench gate.
- [x] R34 — `GlStreamInterface.start()` waits for the queued GL-init task and throws when it fails
      or times out (`gpxstream-app` issue #108) — `3e3d583f4`
      **What changes.** `start()` tracks the GL-init task as a `Future` and awaits it with the same
      bounded-wait-then-throw shape R16 uses for `pendingRelease` just above it. A timeout or an
      exception inside `mainRender.initGl()` surfaces as an `IllegalStateException`. Upstream's
      `secureSubmit` has an empty catch, so the same failure leaves `start()` returning with
      `running` false and `mainRender` possibly half initialised.
      **Why a caller cares.** `StreamBase.startPreview()`, `warmSources()` and `startSources()` read
      `glInterface.surfaceTexture` on the next line with no wait of their own. A swallowed failure
      hands the camera a missing or stale `SurfaceTexture`, which showed up as a false camera-start
      error over a healthy headless recording. Markers: `git grep -n "GPX R34"`.
- [x] R35 — Merge upstream `pedro/master` @ `1285703b` (18 commits, 14 non-merge, past the
      `300d99fe1` R31 base). Carries no new GPX code, so it adds no `GPX R35` marker. What
      arrives:
      - **`QueueAwareBitrateAdapter`** (`cd6ea8378`, `969d335f1`, `c3cc3f57c`, `8af50f092`,
        `3456aa7fe`) — a new congestion-aware bitrate-adaptation strategy in
        `library/util/`, alongside the existing `BitrateAdapter`, reacting to send-queue
        depth rather than only measured throughput. Not referenced anywhere in
        `library`/`encoder`/`common` today — a consumer-side opt-in, not wired to anything
        GPX touches.
      - **Camera2 region-clear fix** (`e34e12c99`). AWB/AE/AF metering-region clearing used
        an invalid zero-size `MeteringRectangle(0,0,0,0,DONT_CARE)`; replaced with a
        rectangle spanning the full sensor active-array size via a new `clearRegions()`
        helper. Lands in `Camera2ApiManager.kt` alongside R23's camera open/close markers,
        but in the unrelated AWB/AE/AF helper functions — no logical overlap.
      - **`BitrateManager.reset()` fix** (`67007d634`) — now also resets `timeStamp` to the
        current time, so a bitrate calculation immediately after a reset/reconnect can't
        compute against a stale timestamp and read a bogus low bitrate from an inflated
        elapsed-time delta.
      - **`StreamBase.kt` teardown reorder** (`0c3e1ee1d`, "stop gl after encoders") — in
        `stopSourcesImp()`, `if (!isOnPreview) glInterface.stop()` now runs after the three
        encoder `.stop()` calls instead of before. This is the one genuine overlap with GPX
        customization: `stopSourcesImp()` sits directly under R30's synchronized-teardown
        wrapper. Auto-merged with no conflict; R30's lock and comments are untouched, only
        the reorder landed — verified by inspection post-merge.
      - **`Camera2Base.setCustomRequest`/`setCustomOnCaptureCompletedCallback`**
        (`da779104f`) — new hooks for a consumer to touch the raw `CaptureRequest.Builder`
        and capture-completed callback. Zero overlap with GPX.
      - **`getSuspendContext` extension** (`378a74100`) — a small coroutine `Continuation`
        helper in `common/Extensions.kt`. Internal-use, unrelated to any GPX path.
      - Housekeeping: AGP 9.3.1→9.3.2, gradle-wrapper 9.6.1→9.7.1, version bump to 2.8.1,
        doc regeneration.

      Zero conflicts on merge (verified twice: once as a throwaway test merge before this
      entry was authorized, once for real when performing it). Marker check: the `GPX`
      marker inventory (178 lines) is byte-identical before and after the merge — nothing
      silently dropped. File coverage: every file still differing from `pedro/master` after
      the merge carries a marker, except two pre-existing R33 test files
      (`TransportPrimerTest.kt`, `TransportConstructionTest.kt`) that predate this sync and
      have no upstream code to mark against.
- [x] R36 — `Camera2ApiManager.kt`: stop leaking a thread per failed camera-session attempt
      (`gpxstream-app` issue #253). `createCaptureSession()` created a brand-new
      `Executors.newSingleThreadExecutor()` on every call and never shut it down, on any
      path — a `SessionConfiguration` executor backs a real, permanently running thread.
      Replaced with one executor reused for the manager's whole life
      (`captureSessionExecutor`), still serializing each session's own callbacks the same
      way. Separately, `startPreview()`'s `onConfigured` callback closed nothing when
      `setRepeatingRequest` threw (the observed field failure: `setRepeatingRequest` throwing
      "Surface was abandoned" against a stale target surface) — unlike the sibling
      `onConfiguredFailed` a few lines below, which already calls `it.close()`. Added the
      matching close. Traced from a field incident (device 74762): one stale preview
      surface + gpxstream-app's own unthrottled camera-open retry (fixed separately in
      #253) produced ~49,000 failed attempts in 71 minutes — one leaked thread each,
      exhausting the process until a hardware reboot recovered it. Neither gap is fixed
      upstream as of `pedro/master` @ `1285703b` (R35).

      **Adversarial review follow-up (Fable, same day), also landed on this branch:**
      `openCameraId`'s `HandlerThread` has a *third* leak path this PR's first commit
      missed — it is only quit via `onClosed`, which never fires if
      `cameraManager.openCamera()` itself throws before the framework registers any
      callback (an id the camera service no longer knows, most often an input that was
      just unplugged — `GpxCameraSource.kt` documents exactly this throw). Fixed by
      wrapping only that call so a synchronous throw quits the looper before
      propagating, scoped narrowly so a later throw from `getCameraCharacteristics`
      (after a genuinely successful open) does not drop that live device's own
      callbacks. Also hardened the `onConfigured` catch's `it.close()` against `close()`
      itself throwing (never-crash) and cleared the stale `cameraCaptureSession`
      reference it would otherwise leave behind; named the shared executor's thread via
      a `ThreadFactory` (the field incident's own thread dump was 49,000
      identically-named `pool-N-thread-1` entries).

      **Known gap, not built here — completing R23's generation guard onto session
      callbacks.** The same review found the shared executor (this PR's first commit)
      widens a pre-existing race: `CameraCaptureSession.StateCallback` (`onConfigured`/
      `onConfigureFailed`) has no generation guard the way `CameraDevice.StateCallback`
      does (R23). A late `onConfigured` for a session whose device has already been
      superseded can call `reOpenCamera`, which closes whatever camera is *currently*
      held — and because every session's callbacks now serialize on one thread instead
      of each getting its own, a stale callback can sit behind a live one for the whole
      3 s `openTimeoutMs` bound instead of firing within scheduler jitter, in principle
      chaining into a self-sustaining open/close loop. Reviewed as not a blocker for this
      PR — it needs `onAskedFor`-style manual camera switching racing a `setRepeatingRequest`
      failure to trigger, which the current consumer's call shape does not exercise —
      but it is a real structural gap. **Closed by R37, below.**
- [x] R37 — completes R23's generation guard onto `CameraCaptureSession.StateCallback`
      (the gap R36's adversarial review found and left open, above). `openCameraId` already
      captures `generation` and its `CameraDevice.StateCallback` already checks
      `openGeneration.get() != generation` before acting; `startPreview` and
      `createCaptureSession` now take that same `generation` and their
      `CameraCaptureSession.StateCallback`'s `onConfigured`/`onConfigureFailed` check it the
      same way, closing a stale session (`closeStaleSession`, mirroring the framework-call-can-
      throw guard `onConfigured`'s existing catch already uses) instead of assigning
      `cameraCaptureSession` or calling `reOpenCamera`/`setRepeatingRequest` against whatever
      camera the manager currently holds. Like R23, R29 and R30, this needs the real Camera2
      framework's own callback timing to exercise the race, so it carries no dedicated unit
      test — build-verified only (`gradlew assembleDebug test` across every module and the
      sample app). Not device-QA'd: it needs the same manual-camera-switch-racing-a-
      `setRepeatingRequest`-failure trigger R36's review named as the reason this wasn't built
      inline, which nothing exercising the fork today produces on demand.
- [x] R38 — extends `CameraCallbacks` (the interface `Camera2ApiManager`/`Camera1ApiManager`
      expose to whatever embeds them) so `onCameraOpened`, `onCameraDisconnected` and
      `onCameraError` all carry the camera id the originating attempt was for. R23/R37 guard
      the manager's own internal state against a stale callback, but neither says anything
      about which camera a callback is *about* once it reaches the consumer:
      `this.cameraId` is reassigned unconditionally at the top of `openCameraId` with no
      generation gate on that assignment — only callback dispatch is gated — so a consumer
      that reads `getCurrentCameraId()` after the callback fires (the only option the old
      zero-arg signature left) can see a newer attempt's camera. `openCameraId` already
      captures `cameraId` per attempt in its own closure; every call site inside it (and
      `startPreview`, now taking `cameraId` alongside `generation`) passes that captured
      value instead of re-reading the field. `Camera1ApiManager` has no String camera id —
      its int index (`cameraSelect`) is passed as `String.valueOf(cameraSelect)`; Camera1's
      open is synchronous with no generation race, so this is a signature match for that
      manager, not a race fix. Traced from a real field incident (device 74762,
      `gpxstream-app` issue #253): a `CameraOpenFailed`/`CameraOpened` storm alternating
      between two camera ids for ~6 minutes. Build-verified only (`gradlew assembleDebug
      test` across every module and the sample app) — like R23/R29/R30/R37, exercising the
      actual race needs the real Camera2 framework's own callback timing, so it carries no
      dedicated unit test. Not device-QA'd, for the same reason R37 wasn't: nothing
      exercising the fork today produces the race on demand.
      **Follow-up caught during review (same PR):** `startPreview`'s own `cameraId` parameter
      shadows the class's mutable `this.cameraId` field, so its two `catch (_:
      IllegalStateException) { reOpenCamera(cameraId) }` blocks (the `setRepeatingRequest`
      failure path — the exact "Surface was abandoned" mechanism from the field incident —
      and the outer `createCaptureSession` failure path) now retry the attempt's own
      captured camera rather than whatever is live. Correct for every other call site in this
      change (reporting must name the attempt's actual camera), but a retry *action* on a
      camera the app has already abandoned wastes a hardware cycle and can contend with
      whatever the app currently wants — the same interference this file's generation guards
      exist elsewhere to prevent, just in the retry direction instead of the reporting one.
      Both sites now check `openGeneration.get() == generation` before retrying, so a stale
      attempt quietly stops instead of reopening the wrong camera.
- [x] R39 — cherry-picked ahead of the next full sync, not part of one: upstream
      `f1c980001` + `cf419bd21` ("rtmp/rtsp: unblock a sender stuck in a socket write on
      disconnect", then "refactor sender stop to delegate close into stop sender").
      `BaseSender.stop()`'s `job?.cancelAndJoin()` doesn't return while the sender coroutine
      is blocked in a `java.io` socket write under TCP backpressure — cancellation can't
      interrupt a blocking write, so a `reConnect` hung for as long as the network took to
      recover. Fix: try a cooperative stop bounded to 1000ms; if it doesn't finish, run a
      caller-supplied `unlockNeeded` callback (closes the socket, which unblocks the write
      with an `IOException`) and try again, bounded again. Lands in `BaseSender.kt`
      (`stop()` gains an `unlockNeeded` parameter) and `RtmpClient.kt`/`RtspClient.kt`
      (pass `{ socket?.close() }`). SRT is unaffected — UDP sends don't block on ACKs.
      Same defect class as R29 (an unbounded join on a blocking call cancellation can't
      interrupt), on a different, non-overlapping path — R29 bounds the recording muxer's
      join, this bounds the network sender's. No GPX markers existed anywhere near the
      touched lines; cherry-picked clean, no conflicts, no inline `GPX R39` marker (adopted
      upstream code, same convention as the R26/R27/R31/R35 merge entries). Comparison
      recorded in `.claude/upstream-sync-2026-09-13-analysis.md`, item 2.
- [x] R40 — cherry-picked ahead of the next full sync: upstream `9a0cd3305` ("fix possible
      stopRecord deadlockW"). Four changes bundled together: (1)
      `AsyncBaseRecordController`'s muxer-drain loop gains `if (!isActive) break` before
      `onWriteFrame(frame)`, so it doesn't start a fresh write on an already-cancelled job;
      (2) `stopRecord`'s bounded join (upstream's own version of R29) drops to 1000ms; (3)
      `BitrateManager.calculateBitrate` and `StreamingStatsMonitor` switch their
      bitrate/stats callback dispatch from `onMainThread` (suspends, waits for the main
      thread to actually run the post) to `onMainThreadHandler` (fire-and-forget
      `Handler.post()`) — breaks a real deadlock shape where `stopRecord()`'s `runBlocking`
      occupies the main thread while a concurrent coroutine is suspended waiting for that
      same main thread to run a posted bitrate callback; (4) `onMainThreadHandler` gains a
      null-`Looper` guard. Adopted (1), (3) and (4) as-is — no GPX marker on any of them,
      none had prior GPX involvement. **Did not adopt (2)**: resolved the cherry-pick
      conflict in favor of keeping `STOP_JOIN_TIMEOUT_MS` at R29's already-authorized,
      bench-verified 3000ms (`gpxstream-app` S8 post-merge review, F1/CRITICAL) rather than
      silently narrowing it to upstream's 1000ms — narrowing an already-shipped, tuned
      constant is a real behavior change, not a mechanical adoption, and needs its own
      reason if it's ever revisited. R29's comment extended (still one `GPX R29` marker,
      not a second tag) to note the divergence and point at the analysis doc. Comparison
      recorded in `.claude/upstream-sync-2026-09-13-analysis.md`, item 3.
- [x] R24 — Tag `2.8.0-gpx2` and bump the pin in `gpxstream-app`. **Done 2026-08-12**: the tag
      was cut at `a88f8d58f` (R28 included) with the consumer's pin move (gpxstream-app #46) for
      the S8 tier flip, superseding the 2026-08-03 hold; `2.8.0-gpx3` followed 2026-08-13 with
      R29/R30, and the consumer's pin sits there now. The consumer's #78 bench pass (2026-08-14)
      exercised R28's scoped re-prepare and concurrent-encoder path on the PDT.

      The item-specific bench provocations below have no recorded pass — the boxes stay unticked
      as standing watch items, not as a tag gate (the ordinary paths they sit on have run on the
      bench since without incident):
      - [ ] **R23, the bounded camera open.** Its changed paths are the ones a healthy open never
            takes — the timeout, and a framework callback arriving for an abandoned attempt. Provoke
            them rather than waiting for them.
      - [ ] **R25, frame-rate ranges from a named camera.** This changes every open. The old
            behaviour was tolerated by this hardware, so the expected outcome is no visible change;
            a *difference* is the thing to look for.
      - [ ] **R26, the buffer pool.** The reason this is on the list rather than trusted to the
            build: it touches every encoded frame on both the stream and the recording path, and a
            buffer recycled while still in flight corrupts picture or sound instead of crashing.
            Upstream ships unit tests for the pool and guards against a double release, but nothing
            covers the in-flight case on real hardware. Watch a stream and a recording long enough
            for the pool to reach steady state, and check the recording plays back clean — a
            corrupt frame is far easier to see in the file than on a live viewer.
      - [ ] **R27, the send-job restart.** `BaseSender.start()` now cancels and joins any previous
            job before starting, on every `startStream`. Expected outcome is no visible change; a
            connect that hangs or a reconnect that does not resume is the thing to look for.
- [x] R41 — a second, independent camera source (`gpxstream-app` issue #272, Decision 4).
      Andy's ruling (2026-09-13) drops the bandwidth/thermal bench-test gate this work was
      previously parked behind; ordinary bench QA applies once it exists, same as any other
      slice. Full detail lives in `.claude/gpx-branch-policy.md`'s "Verification status"
      section (the one home for this claim); summary here for the checklist record:
      - `Camera2ApiManager` needed no new open/close code — every piece of its state
        (`openGeneration`, `captureSessionExecutor`, `cameraDevice`) was already per-instance,
        so two independent instances already run fully isolated, each with its own bounded
        open and generation guard (R23/R36/R37/R38) for free. What's new is
        `Camera2ApiManager.canOpenConcurrently(context, cameraId, otherCameraId)`, backed by
        `CameraManager.getConcurrentCameraIds()` (API 30+) — a real per-device HAL constraint,
        never assumed.
      - `MainRender`/`GlStreamInterface` gain a second, lazily-initialized GL input pipeline;
        `GlInterface` gains `getSecondarySurfaceTexture()`/`getSecondarySurface()` and
        `setStreamSource(GlCameraSource)`/`setRecordSource(GlCameraSource)`, mirroring fork
        change 8's per-target-setter shape. A GL-side texture rebind only — zero edits to
        `StreamBase.kt`, no `prepareVideo`/encoder/muxer path touched. `OpenGlView` throws on
        the two new getters (no second pipeline to bring up) and no-ops the two setters.
      - New file: `library/src/main/java/com/pedro/library/view/GlCameraSource.kt` (the
        `PRIMARY`/`SECONDARY` enum `setStreamSource`/`setRecordSource` take). No upstream code
        to mark against, same as R33's two test files.
      - Preview, multi-preview and photo capture are deliberately unchanged — Decision 4 names
        only the stream and record targets, so those three keep drawing the primary/filtered
        pipeline regardless of `setRecordSource`. Noted as a known, deliberately out-of-scope
        asymmetry with R54/R55's overlay-follows-record precedent, not a gap in this
        item.
      - `gradlew clean assembleDebug test` passes across every module and the sample app.
        Marker check: `git grep -n "GPX R41"` finds all 26 sites across the 5 changed files
        plus the 1 new file. Not bench-verified — no device access this session; the next bench
        pass needs to check whether the fleet PDT's camera HAL reports a concurrent-capable id
        combination, and whether the record target's base picture genuinely shows the second
        camera's own feed independent of the stream target when both are opened together.
- [x] R42 — a WHIP inbound-silence signal (`gpxstream-app` issue #240, authorized by Andy
      2026-09-22). R14's `mediaPlaneIn` counter already counted the server's media-plane packets
      — for a send-only publisher, its RTCP feedback on the stream — but nothing read it, and a
      count cannot show that the feedback has stopped. `StreamBaseClient.getInboundSilenceMs()`
      (R7) therefore returned its -1 stub for WHIP, so the consumer's liveness watchdog could
      only see local bytes leaving the device, never whether the ingest was still receiving them.
      - New `whip/src/main/java/com/pedro/whip/utils/InboundSilenceTracker.kt` (moved to `common/src/main/java/com/pedro/common/` by R95): the time of the
        last inbound media-plane packet, on `TimeUtils.getCurrentTimeMillis()` (elapsed realtime,
        so a wall-clock change cannot fake a silence — unlike R7's `System.currentTimeMillis()`).
      - `WhipClient`: stamps the tracker beside `mediaPlaneIn`'s increment in `handleMessages`
        (the 128..191 range only; STUN and DTLS traffic proves the ICE session is held, not that
        media is arriving), starts it at DTLS success the way R7 starts SRT's at handshake
        completion, and clears it at the end of `disconnect()` on both the stop and the retry
        path. `getInboundSilenceMs()` returns -1 while not streaming or not yet established.
      - `WhipStreamClient.getInboundSilenceMs()` delegates to it, which covers both `WhipStream`
        and R33's `WhipTransport`. `StreamBaseClient`'s R7 KDoc updated to name WHIP.
      - Deliberately no fork-side dead-link watchdog of the kind R7 gives SRT: the value is only
        exposed, and the consumer judges it. The negotiated offer carries `a=rtcp-mux` and no
        `a=rtcp-fb`, so the server's feedback is plain RTCP reports at their own interval, and the
        consumer's threshold is derived from that interval (`gpxstream-app` issue #240).
      - Tests: `whip/src/test/java/com/pedro/whip/InboundSilenceTest.kt` — the tracker's
        arithmetic, and that `handleMessages` stamps on an RTP/RTCP first byte but not on STUN
        or DTLS. `gradlew clean assembleDebug test` passes across every module and the sample
        app. Not bench-verified: the bench needs to confirm the Millicast ingest's RTCP cadence
        (the throttled `media-plane in from server: N` logcat line gives it) and that a silence
        is reported when the ingest stops receiving.
- [x] R43 — cherry-picked ahead of the next full sync: upstream `54b196108` ("audio: do not
      forward the codec config buffer as an encoded frame"). `AudioEncoder.checkBuffer` now
      returns false for a `BUFFER_FLAG_CODEC_CONFIG` buffer, ahead of `checkValidTimeStamp`.
      MediaCodec's first audio output is the codec config (for AAC, the 2-byte
      AudioSpecificConfig). Until now it went downstream as an ordinary frame: a bogus audio unit
      on every stream start (RTMP, SRT and WHIP alike), and a possible bogus first sample in a
      recording. For this consumer's `Mpeg2TsMuxerRecordController`, that happens on a cold
      `startRecord` (a race with the video side reaching `RECORDING`) or on an audio encoder
      restart mid-recording; a clip transmuxed across that point carries it into the MP4. Safe
      to drop, because every path the consumer uses builds its audio config from sample rate and
      channel count, never from this buffer: the RTMP sequence header, the per-frame ADTS header
      for SRT and TS recording, and the WHIP Opus SDP. It also stops the config buffer seeding
      `oldTimeStamp`; there is no interaction with R9, which lives in `start()`. Adds
      upstream's `AudioEncoderCheckBufferTest`. No GPX markers existed on the touched method;
      cherry-picked clean, no conflicts, no inline `GPX R43` marker (adopted upstream code, same
      convention as R39/R40). Analysis in `.claude/upstream-sync-2026-09-22-analysis.md`, item 1.
- [x] R44 — cherry-picked ahead of the next full sync: upstream `562973772` ("srt: limit
      retransmissions to avoid a NAK-driven retransmit storm"). A receiver that re-reports
      unrecovered losses every NAK interval (libsrt's live-mode `SRTO_NAKREPORT` does) made
      `CommandsManager.reSendPackets` resend the same packets repeatedly, which amplifies loss on
      a bottlenecked uplink. Now:
      - A token bucket caps retransmits at `retransmitOverheadPercent` (default 25) of an
        estimated media rate, with a burst of up to 0.5 s of media. Packets go oldest-first.
      - A packet that cannot arrive before its latency expires is skipped, as is a re-report
        inside `max(rtt + 4·rttVariance, 20 ms)`.
      - `setRetransmitOverhead(percent)` sits on `SrtClient` and `SrtStreamClient`; `<= 0`
        restores the unlimited behavior.
      - `packetsLostUnique` counts each lost sequence once.

      Touches `CommandsManager.kt` and `DataPacket.kt` (neither had GPX changes), plus
      `SrtClient.kt` and `SrtStreamClient.kt`. Their GPX R7, R8 and `GPX patch` regions lie
      outside every hunk, so the cherry-pick applied clean with no conflicts. R7's silence
      timestamp is stamped before the NAK branch runs, so capping retransmits can only shorten
      the time between reads. The consumer's `srtLatency` feeds the cap (expiry skip, resend-gate
      ceiling, burst floor) as milliseconds, which is the unit it arrives in.
      `setRetransmitOverhead` is not exposed on `GenericStreamClient`, so the consumer runs at
      the default 25% until a passthrough is added as its own change. Adds upstream's
      `CommandsManagerTest`. No inline `GPX R44` marker (same convention as R39/R40).
      Analysis, including the libsrt comparison, in
      `.claude/upstream-sync-2026-09-22-analysis.md`, item 2.
- [x] R45 — serialize GL start and video-source start (`gpxstream-app` flight-recorder audit of
      device 74762, two cold boots on 2026-09-23 and 2026-09-26; approved by Andy 2026-09-29).
      **The bug.** `GlStreamInterface.running` turns true only at the end of the GL-init task. The
      callers of `start()` — `StreamBase.startPreview` (Main thread), `warmSources`, and
      `startSources` (record or engine thread) — each did `if (!glInterface.isRunning)
      glInterface.start()`, and only `startSources` held `lifecycleLock`. When one PrepareSucceeded
      fires a preview start and a record start together, both passed the check. `start()` is not
      re-entrant: the second call `shutdownNow()`s the first caller's executor and rebuilds the
      EGL surface manager and handler thread, killing the first caller's in-flight init. Field
      result: `GL init failed` on whichever side lost, and a dead preview surface. The same shape
      existed one step later: both callers then did `if (!videoSource.isRunning())
      videoSource.start(...)`, which could open the camera twice.
      **The fix.**
      - `GlStartGate` (new, `library/.../view/GlStartGate.kt`, pure Kotlin so it is unit-testable)
        holds one monitor across `GlStreamInterface.start()` and `stop()`. Inside it `start()`
        returns at once if `running` is already true, so a losing caller waits for the winner's
        init and then reuses it. If the winner failed, `running` is still false and the waiter
        makes its own attempt, so R34's throw-on-failure/timeout behaviour is unchanged for every
        genuine failure. `stop()` shares the monitor, so it cannot land inside a start's init
        (before: init could set `running = true` after `stop()` cleared it, on a GL context about to
        be released).
      - `StreamBase.startVideoSourceIfNeeded()` puts the video-source check-plus-start under
        `videoSourceStartLock`; the three sites (`startPreview`, `warmSources`, `startSources`)
        call it.
      **Lock order, one-way.** `lifecycleLock` → `videoSourceStartLock` (only `startSources`
      nests them). `startPreview` and `warmSources` take only `videoSourceStartLock`. The GL gate is
      taken by `start()`/`stop()` and is never held while calling into `StreamBase`; the GL
      executor thread never takes it. Nothing holding the gate or `videoSourceStartLock` waits on
      `lifecycleLock`. The gate is never held while invoking an app callback. **`videoSourceStartLock`
      is not fully clear of them**, checked in `Camera2ApiManager.openCameraId`: `onCameraOpened`,
      `onCameraDisconnected` and the open-failed `onCameraError` fire on the camera's own handler
      thread (`onCameraOpened` after the open latch counts down), so they run outside the lock. But
      `onCameraChanged` (after a successful open) and the abandoned-open `onCameraError` fire on the
      calling thread, i.e. inside `videoSource.start()` and so under `videoSourceStartLock`
      (and, from `startSources`, `lifecycleLock` as before R45). A same-thread re-entry is safe; a
      callback that waits on another thread which needs the lock is stalled until the start returns
      (bounded). Nothing in this library does that.
      **Main-thread cost.** Main already blocked in `start()` for the whole GL init (up to 5 s, plus
      the 0.3 s prior-release wait) as the only caller; a waiter now waits at most that long for the
      winner. A Main waiter on `videoSourceStartLock` waits at most the 3 s camera-open bound (R23).
      `stop()` on Main can wait behind a start in progress, bounded the same way.
      **Knowingly untouched.**
      - `addMediaCodecSurface`/`removeMediaCodecSurface` and the record variants submit to
        `executor?` without the gate. They are single submits to the current executor, and a submit
        to an executor that a concurrent start replaced is dropped; making them wait would put Main
        behind GL init for no failure seen in the field. Not widened.
      - Legacy `DisplayBase` and `FromFileBase` call `glInterface.start()` without the
        `isRunning` guard. Behaviour change: while the GL is running it is now a no-op instead of a
        restart. Neither restarts a live GL on purpose, and `gpxstream-app` uses `StreamBase` only.
      - Video-source *stop* paths (`stopPreview`'s `videoSource.stop()`, `stopSourcesImp`) do not
        take `videoSourceStartLock`, so a `stopPreview()` racing a `videoSource.start()` mid-camera-open
        is unchanged by R45 (a named gap); a stop racing a start is left as it was before R45 (I did not
        verify how far R23's generation guard covers it), and making Main wait behind a camera open
        on stop was not asked for. `changeVideoSource` is a
        swap, not a check-then-start, and is untouched.
      **Tests.** `GlStartGateTest` (5 cases: two concurrent starts do one real start, a loser does
      not restart after a winner, a failed winner surfaces and the next caller retries, stop waits
      for a start in progress, start after stop is fresh). Written first; with an unserialized
      stand-in the two race cases fail. The real GL bring-up, `StreamBase`'s use of the gate and
      `videoSourceStartLock`, and the camera are not exercised by any test: the GL classes cannot
      construct on the plain JVM and `StreamBase` cannot either. Those parts are covered by code
      reading and the bench regression pass only. The race is intermittent and cannot be forced on
      demand, so a bench run is a regression pass, not proof. Markers: `git grep -n "GPX R45"`.
- [x] R46 — SRT socket timeout computed in the wrong unit (`gpxstream-app` issue #337; approved by
      Andy 2026-09-30).
      **The bug.** `SrtClient.connect` set `socketTimeout = (commandsManager.latency / 1000L) + 1000L`
      with a comment calling latency microseconds. `CommandsManager.latency` is milliseconds
      (`var latency = 120 //in millis`; `latencyUs = latency * 1000` elsewhere in that class), so the
      result was about 1000 ms at every latency up to 1999 ms (1002 ms at 2000 ms) instead of
      latency + 1000.
      **Where `socketTimeout` is used.** (1) The total handshake budget: R8's `handshakeDeadlineMs` is
      `now + socketTimeout`, computed once and shared by the induction and conclusion phases.
      (2) After the handshake, `setReadTimeout(socketTimeout)` is the receive loop's read timeout.
      (3) The text of the "Poll timed out" messages.
      **What R8 makes of it.** R8 re-knocks on a doubling gap: 250, 500, 1000, then capped at 2000 ms,
      so knocks land at 0, 250, 750, 1750, 3750 ms. A 1002 ms budget fits three knocks (0, 250, 750)
      and can never reach the multi-second quiet gaps R8's own comment says a server holding a prior
      session needs. The bug therefore kept R8's backoff from ever engaging, at any latency. With the
      fix, latency 2000 gives 3000 ms: four knocks, the last at 1750 ms. A fifth knock needs a budget
      of at least 3750 ms, which is latency of at least 2750 ms.
      **The fix.** `socketTimeoutMsFor(latencyMs)` (new, `srt/.../srt/HandshakeTimeout.kt`, pure) is
      `latencyMs.coerceAtLeast(0) + 1000`, called at the connect site. A negative `latency=` from a URL
      counts as zero. The expression is unchanged in intent (latency plus one second); only the unit
      is corrected.
      **Post-handshake read timeout grows too** (3000 ms at latency 2000, 31 s at the 30000 ms
      ceiling). Harmless: `handleServerPackets` continues on a timeout, R7's inbound-silence watchdog
      runs on its own 1 s tick and fires at 5.5 s regardless of the read timeout, and `disconnect`
      closes the socket before it cancels the job, so a long read does not delay teardown.
      **Knowingly untouched.** The two handshake phases share one deadline, as R8 wrote it. The
      budget floor and the clock were found in the same review and are R48 and R49 below.
      **Tests.** `HandshakeTimeoutTest` (5 cases: 2000 ms gives 3000, the library default, zero, the
      ceiling and `Int.MAX_VALUE`, negative values). With the old expression restored 4 of the 5 fail.
      The connect path itself is not exercised: `SrtClient` needs a live UDP peer. Markers:
      `git grep -n "GPX R46"`.
- [x] R47 — the WHIP receive loop no longer dies silently (`gpxstream-app` issue #338; approved by
      Andy 2026-09-30).
      **The bug.** `WhipClient`'s `dispatchJob` ran `while (isActive) { try { handleMessages(...) }
      catch (_: Exception) { break } }`: any exception ended the reader with no report and no log, while
      the client kept saying it was streaming. With the reader gone nothing counted the server's RTCP, so
      R42's inbound-silence reading climbed on a healthy ingest (a false recovery), and the server's
      STUN consent checks went unanswered. With `SocketType.JAVA` a plain read timeout (5 s by default)
      was enough to kill it; the default `KTOR` UDP socket has no read timeout, so there the triggers are
      a socket error or a close.
      **The fix.** `ReceiveLoop` (new, `whip/.../utils/ReceiveLoop.kt`, pure) owns the loop:
      - Our own cancellation: rethrown, nothing reported (`ensureActive()` after the catch).
      - A failure after we closed the socket: nothing reported. `iceSocket !== socket` is the test;
        `disconnect()` clears the field before closing, so the field already says "closed on
        purpose" when the read fails (the DTLS close is covered by R58).
      - `SocketTimeoutException`: survived, read again. A quiet link is R42's job.
      - Anything else, including a cancellation raised by the socket while this coroutine is still
        active: reported once through `connectChecker.onConnectionFailed("Receive loop failed, ...")`
        (guarded on `isStreaming`, so a stop racing a fault reports nothing after `onDisconnect`) and
        the loop ends. The loop does not retry: a read on a broken socket fails at once every time,
        so retrying would spin. The consumer's reaction tears the session down and starts a new loop
        (checked in `gpxstream-app`: `ConnectionFailed` while `Streaming` enters its recovery).
      - The report itself cannot crash the process: `onFault` throwing (a consumer callback, or no
        Main dispatcher) is caught and dropped, cancellation aside. The loop runs in a child job with
        no exception handler, so an escape would reach the thread's uncaught handler. Same guard as
        `BaseSender`'s stats reporting.
      **Knowingly untouched.** The ICE and DTLS failure paths close the socket then null the field, in
      that order; their `dispatchJob` is cancelled first or does not exist yet, so the ordering does not
      matter there. A stray fault inside the STUN-reply branch of `handleMessages` stays swallowed by
      its own inner `catch`, as before.
      **Tests.** `ReceiveLoopTest` (6 cases: a throwing handler reports once and is not retried, cancel
      reports nothing, a failure after close reports nothing, timeouts are survived then a real fault is
      reported once, a socket-raised cancellation is a fault, a throwing reporter does not escape). With
      the old catch-and-break restored, 3 of the first 5 failed (the reporter case was added after that
      check); the cancellation and closed-on-purpose cases pass there too, since the old loop was also
      quiet for those, and stay as guards on the new semantics. `WhipClient.connect` itself is not
      exercised (it needs a live ingest). Markers: `git grep -n "GPX R47"`.
- [x] R48 — a floor on the SRT handshake budget (`gpxstream-app` issue #337; approved by Andy
      2026-09-30).
      **The gap.** With R46 the handshake budget is latency + 1000 ms: 3000 ms at the consumer's
      default 2000 ms latency. R8's knock after a full capped 2000 ms gap goes out at 3750 ms, so any
      latency under 2750 ms still ended the handshake before that knock, which is the one R8's own
      comment says a server holding a prior session answers.
      **The fix.** `handshakeBudgetMsFor(latencyMs)` = `max(socketTimeoutMsFor(latencyMs),
      HANDSHAKE_BUDGET_FLOOR_MS)`. The floor is derived from R8's constants, not typed in:
      `firstCappedKnockMs()` walks the schedule (3750 ms) and one poll window (250 ms) is added for
      the reply, giving 4000 ms. R8's two constants moved from `SrtClient` to `HandshakeTimeout.kt`
      beside it, unchanged. The post-handshake read timeout stays `socketTimeout` (no floor needed
      there). The "Poll timed out" messages now name the budget actually used.
      **Cost.** An unreachable server now fails after 4 s instead of 3 s at 2000 ms latency. The
      consumer's own start timeout is `clamp(srtLatency + 2000, 7000, 15000)` ms, at least 7 s, so
      the handshake still reports first.
      **Knowingly untouched.** Both phases still share the one deadline: if the induction reply only
      comes on the 3750 ms knock, the conclusion phase has about 250 ms left. Giving each phase its
      own budget is a separate change.
      **Tests.** `HandshakeTimeoutTest` gains 3 cases (the schedule gives 3750 and the floor 4000; low,
      zero and negative latencies get the floor; latencies above it keep latency + 1000). With the
      floor removed, the low-latency case fails. Markers: `git grep -n "GPX R48"`.
- [x] R49 — SRT's silence timer and handshake deadline on a monotonic clock (`gpxstream-app` issue
      #341; approved by Andy 2026-09-30).
      **The bug.** R7's inbound-silence timer, `getInboundSilenceMs()` (which the consumer's liveness
      watchdog reads) and R8's handshake deadline all used `System.currentTimeMillis`, a wall clock
      the system can step, for example on a network time sync after the cell radio registers. A
      forward step of more than 5.5 s read as inbound silence and failed a healthy link; a backward
      step hid a real silence until the clock caught up.
      **The fix.** `SrtClient.nowMs` (default `TimeUtils.getCurrentTimeMillis`, elapsed realtime, the
      clock R42 uses) replaces all six reads. It is an `internal var` only so tests can drive time.
      The `lastInboundMs == 0L` "not started" check still holds: elapsed realtime is milliseconds
      since boot and is never 0 on a running device.
      **Tests.** `SrtClockTest` (1 case: with `SystemClock.elapsedRealtime` mocked, the client's clock
      follows it). With the wall clock restored it fails. The timer and deadline logic themselves
      need a live peer and are not exercised. Markers: `git grep -n "GPX R49"`.
- [x] R50 — a photo readback follows the record target's camera (`gpxstream-app` issue #831; fork
      edit approved by Andy 2026-10-21).
      **The bug.** With the recording riding the second camera (R41, `setRecordSource(SECONDARY)`),
      the record encoder block of `GlStreamInterface.draw` drew from the second camera, but the
      photo block always drew `mainRender.drawScreen`, which samples the first (stream) camera, and
      then burned the recording's overlay (R55) over it. The consumer takes its VOD
      thumbnails and scrubber tiles through that readback, so on a split unit they showed the
      stream's camera while the file held the recording's.
      **The fix.** `MainRender.drawScreenFromSecondary` mirrors `drawScreenEncoderFromSecondary` for
      the photo draw call: it draws the second source's texture with `ScreenRender.draw`, restores
      screenRender's texture id to `lastTexId` (the preview draws later in the same frame from that
      id), and answers false when the second source was never brought up. The photo block draws
      through it when `recordSource == SECONDARY` and falls back to `drawScreen` otherwise, the same
      shape as the record encoder block. The size, orientation, flip and viewport arguments are the
      ones the photo draw already passed, and `takePhoto(width, height, ...)` (R5) is untouched. With
      `recordSource == PRIMARY` the code path is the one before this change.
      **Tests.** `MainRenderPhotoSourceTest` (the false answer with no second source, including
      hostile sizes). Bringing the second source up and the draw need an EGL context and are not run
      on the plain JVM. Not bench-verified at the commit. Markers: `git grep -n "GPX R50"`.
- [x] R51 — the second camera source has its own rotation (`gpxstream-app` issue #833; fork edit
      approved by Andy 2026-10-21, option A, the per-source fix).
      **The bug.** `MainRender.initSecondarySource` builds a fresh `CameraRender`, whose constructor
      sets rotation 0, and nothing set it again: `setCameraRotation` (reached by
      `GlStreamInterface.setOrientationConfig` and `setCameraOrientation`) turns the first source only.
      With the recording riding the second camera (R41) its picture was drawn unturned while the
      first camera's was turned by the session's way-up, so every camera (HDMI, USB, built-in) came
      out a fixed quarter turn off as the recording's own capture. The first and second camera can
      be different kinds, and the right angle depends on the kind (a built-in sensor follows the
      unit, an HDMI or USB input does not), so mirroring the first source's angle is not enough.
      **The fix.** `MainRender.setSecondaryRotation(Int)` and
      `GlStreamInterface.setSecondaryCameraOrientation(Int)`, a counterpart to
      `setCameraRotation` / `setCameraOrientation` for the second source only. `MainRender`
      remembers the angle (`secondaryRotation`) and applies it to the second `CameraRender` when it
      exists; `initSecondarySource` applies the remembered angle to the render it builds, because the
      second texture is fetched on first request, after the consumer has chosen its angle. The
      angle outlives a release and re-bring-up of the second source inside one `MainRender`; a new
      `MainRender` starts at 0. No flip: nothing on the `GlStreamInterface` path sets a camera flip.
      **Tests.** `MainRenderSecondaryRotationTest` (the angle is remembered with no second source,
      the last one wins, the first camera's angle is not touched, hostile angles) and
      `MainRenderSecondaryRotationApplyTest` (the angle is applied to the render `initSecondarySource`
      builds and to a render that exists, through a stand-in render whose GL setup does nothing; the
      apply-on-build tests fail with that line removed). The real GL setup and the picture itself need
      an EGL context and are not run on the plain JVM; only a device shows that the picture is upright
      (bench-confirmed upright for USB, HDMI and the built-in camera at a fixed landscape mount,
      2026-10-21). `secondaryCameraRender` and `secondaryRotation` are both volatile, so the build and a
      concurrent setter cannot both miss each other's write. Markers: `git grep -n "GPX R51"`.
- [x] R52 — merge of upstream `pedro/master` @ `f1bbda7ca` (28 non-merge commits past R35's
      `1285703ba`) with the R46–R51 line, on branch `gpx-alpha1` (owner request 2026-10-27: audit every
      GPX override against upstream's fixes, keep what is still valid, take upstream where it covers
      ours). `gpx-2.8` (R46–R49) and `gpx/833-second-camera-rotation` (R50–R51) were merged first; only
      this plan file conflicted, and both sides only appended to it.
      **What arrives.** Upstream moved SRT retransmission into `PacketRetransmission.kt` and added a
      server-silence option (`d26c52d27`, `c72bf1b1c`, `5f23924b1`, `442ee5b58`, `562973772`,
      `40dfaeff0`, `ff8f83254`); gave WHIP a DTLS client role with RFC 3711 RTCP keys, a bound UDP
      socket and a longer handshake wait (`7a488651c`, `bedbb973f`, `bc0a2dd4e`, `9881eb61c`,
      `25afaaa65`, `648c686ca`, `8fa9817e5`); moved filter release into `BaseFilterRender`
      (`d2655d666`, `023f4369b`); and corrected `DtlsTransport.send` slicing. The rest is
      RTMP/RTSP socket plumbing, URL validation and GIF null handling, none of it on a path this
      consumer runs.
      **Conflicts and how each resolved.**
      - `AudioEncoder.checkBuffer` (R43, a cherry-pick of `54b196108`): took upstream; the two sides
        differ only in comment layout.
      - `CommandsManager.kt` and `DataPacket.kt` (R44, a cherry-pick of `562973772`): took upstream
        whole. `PacketRetransmission` keeps everything R44 had (token bucket, resend gate, latency
        skip, unique-loss count) and adds a warm-up window for the media-rate estimate, an immediate
        follow of a rising rate, and a `setRetransmitOverhead` passthrough on `GenericStreamClient`
        that R44 noted as missing. `CommandsManagerTest` is upstream's.
      - `AsyncBaseRecordController.stop` (R29 against upstream's own bound, adopted as R40): kept R29's
        3000 ms join. Upstream's is 1000 ms. R29's value was bench-verified; narrowing it is a
        separate decision. The now-unused `milliseconds` import was removed.
      - `MainRender.release`: kept R41's second-source release and switched the filter loop to
        upstream's `releaseFilter()`.
      - `SrtClient`: kept R7, R8, R46, R48 and R49 whole and took upstream's `packetsLostUnique`,
        `setRetransmitOverhead` and `updateRtt` call. Upstream's optional `setServerSilenceTimeout`
        (default off) now sits beside R7's always-on inbound-silence watchdog; R7 stays because it is
        what feeds the consumer's `getInboundSilenceMs()` and runs on its own tick on a monotonic
        clock. Nothing turns upstream's option on.
      - WHIP (`WhipClient`, `SdpInfo`, `SdpParser`, `DtlsClient.kt`): R14's DTLS client role is
        retired and upstream's `DtlsClientConnection` / `DtlsServerConnection` are used. They offer the
        same use_srtp extension, check the same fingerprint, answer a certificate request and export the
        same keying material, and they also derive separate SRTCP keys (R14 reused the RTP keys for
        RTCP) and reject a server that does not accept the SRTP profile. `DtlsClient.kt` was deleted.
        `SdpInfo.setupRole` became upstream's `isActiveMode` (same rule: only an explicit "active"
        makes us the DTLS server). The ICE socket is now bound with a remote address instead of
        connected, as upstream does, so packets from another port are not dropped.
        **Kept from R14:** the bounded ICE binding and nomination retransmit (500 ms, 14 attempts) and
        the failure messages that name the step; the release of the ICE socket on stop and on a failed
        attempt; the media-plane packet count; the 1200-byte packet cap; the SDP offer log; the
        "msid-semantic: WMS" form Millicast accepts; and `lastOrNull` in `SdpParser.extractContent`
        (upstream's version still throws on a missing field). Upstream's loop no longer waits for the
        server's own binding request before nominating (an ice-lite server such as SRS never sends one),
        and the retransmit loop takes that rule too. **Kept R42 and R47** unchanged in behaviour: the
        inbound-silence clock and the reported, non-silent receive-loop fault.
      **Per-item outcome.**
      | Item | Outcome |
      |---|---|
      | R7, R8, R46, R48, R49 | kept; upstream's optional silence check coexists, off |
      | R9 | kept; `AudioEncoder` timestamp code not touched by the merge |
      | R12, R29 | kept; R29's 3000 ms join stays over upstream's 1000 ms |
      | R14 | split: DTLS client role retired for upstream's; ICE retransmit, socket release, packet cap, offer shape, SDP guard kept |
      | R41, R50, R51 | kept; `MainRender.release` uses upstream's `releaseFilter()` |
      | R42, R47 | kept |
      | R40, R43, R44 | retired into upstream (they were cherry-picks of its commits) |
      | every other item | file not touched by upstream's range; unchanged |
      **Marker check.** The inventory moved from 257 to 250 marker lines: seven R14 lines retired
      with the DTLS client role, and no others. Every file that differs from `pedro/master` and was
      GPX-marked before still carries a marker; `TransportPrimerTest.kt` and
      `TransportConstructionTest.kt` stay unmarked (wholly new R33 tests).
      **Verification.** `gradlew assembleDebug test --rerun-tasks` passes across every module (380 tests,
      0 failures). A read-only review of the WHIP and SRT merge found nothing the merge broke. Two
      points it raised stay on the watch list: the offer now pairs upstream's per-stream `msid` lines
      with the "msid-semantic: WMS" form Millicast needs, which only a live publish settles; and the
      ICE retransmit needs the `KTOR` socket type (the default, and the one the consumer uses),
      because a `JAVA` socket's blocking read cannot be cancelled by the 500 ms timeout. Not
      exercised on a device. For the bench: a WHIP publish to the Millicast ingest (passive answer, so the DTLS
      client path now runs upstream's code), an SRT publish with induced loss (retransmit budget), and
      a record stop under a stalled write.
- [x] R53 — the WHIP media socket drops datagrams from any host but the chosen remote candidate
      (an automated security review of the R52 push, 2026-10-27; fork edit approved by Andy the same
      day).
      **The gap.** Upstream's change in R52 binds the UDP socket instead of connecting it, so a
      server may answer from a different port. That also stopped the OS from dropping datagrams from
      other hosts. Anything that reached the port went to STUN, to the DTLS handshake queue, or, when
      its first byte was 128–191, stamped R42's inbound-silence clock, so a forged packet could hide a
      real silence from the consumer's liveness check. A forged DTLS packet cannot create a session
      (the server's certificate fingerprint is checked) but can disturb a handshake.
      **The fix.** `PeerAddress.isSameHost` and `UdpStreamSocket.readFrom(peerHost)`
      (`whip/.../utils/PeerAddress.kt`) read until a datagram from the remote candidate's host
      arrives and drop the rest. The port is not compared, for the reason above. The IP is compared
      ignoring case, scope id, brackets and the IPv4-mapped IPv6 form; a remote that is not an IP
      literal accepts any source. The ICE binding and nomination loops and `handleMessages` all read
      through it.
      **Tests.** `PeerAddressTest` (8 cases, including hostile hosts) and one `InboundSilenceTest`
      case that sends a forged RTP packet from another host and checks the clock is not stamped; with
      `handleMessages` reading unfiltered it fails. Markers: `git grep -n "GPX R53"`.

- [x] R54 — a second overlay render plane for the record target, `GlInterface.setRecordOverlay`
      (S12 overlay editor in `gpxstream-app`) — `3955f0fe6`
      A second `StreamOverlayRender` instance draws into the record encoder surface only, so the
      stream and the recording file can carry different overlay composites. `OpenGlView` has the
      matching no-op. Numbered here on 2026-10-27; the markers read `GPX R54`.
      Markers: `git grep -n "GPX R54"`.
- [x] R55 — the record target's overlay is also drawn into photo captures — `6a053ff56`
      The photo block of `GlStreamInterface.draw()` calls `recordOverlayRender.draw(...)` after
      `mainRender.drawScreen()` and before the bitmap readback, so a VOD thumbnail matches the
      recording file. R50 later made the same block follow the record target's camera. Numbered here
      on 2026-10-27. Markers: `git grep -n "GPX R55"`.
- [x] R56 — `GlInterface.setPreviewFrameListener`, a local-preview liveness signal
      (`gpxstream-app` issue #215) — `054e96fdb`
      A listener fires once per GL frame drawn into the attached preview, after the preview's
      `swapBuffer()`, independent of streaming and recording state. It is exception-isolated, does
      nothing unless set, and `OpenGlView` has the matching no-op. The consumer builds its
      preview-liveness watchdog on it without a second listener on the camera's `SurfaceTexture`,
      which the render loop claims. Numbered here on 2026-10-27. Markers: `git grep -n "GPX R56"`.

- [x] R57 — WHIP connect job: a stop during connect is not reported as a fault, and a failed
      attempt releases its media socket (the R53 audit's follow-ups, 2026-10-27; fork edit approved
      by Andy the same day)
      **What a person sees.** Pressing stop while the app is still connecting no longer ends with an
      "Error configure stream" failure. `disconnect()` closes the media socket, the connect job's
      read then fails, and the failure handler used to report that as a fault. It now recognises the
      socket as closed on purpose (`iceSocket` no longer points at it), logs it and returns, and a
      cancelled attempt ends without a report.
      **Socket release.** An exception in the connect job closes the socket that attempt opened. A
      missing DTLS certificate or fingerprint after nomination closes it and reports a failure; it
      returned silently with the socket open before. `candidateResponses`, written and never read, is
      removed.
      **Not changed.** Three earlier silent `return@launch` lines (no local or remote ICE username
      fragment, no remote candidates) still end the attempt without a report; they open no socket.
      **Known and accepted.** The ICE retransmit cannot work with `SocketType.JAVA`, because a
      blocking read there cannot be cancelled by the 500 ms timeout; the app uses the default
      socket type. The DTLS wait is 10 s (upstream's value) where the fork's was 5 s, so a failed
      handshake is reported up to 5 s later.
      **Tests.** The attempt needs a live signalling server and sockets, so the decision has no unit
      test; `:whip:testDebugUnitTest` is green. For the bench: stop a WHIP publish while it is
      still connecting and check no "Error configure stream" failure follows.
      Markers: `git grep -n "GPX R57"`.
- [x] R58 — a stop of a running WHIP stream is not reported as "Receive loop failed" (fork edit
      approved by Andy 2026-10-28; found on the bench PDT the same day)
      **What a person sees.** Nothing: the consumer is already stopping when the report arrives and
      ignores it. The blackbox, though, held a `ConnectionFailed(reason=Receive loop failed,
      ProducerCoroutine was cancelled)` entry on every WHIP stop of a running stream, two of two on the bench.
      **The cause.** `disconnect()` closed the DTLS connection first. That fails the receive loop's
      read (a cancellation from the DTLS transport's producer) while `iceSocket` still pointed at the
      media socket, so R47's `isClosing` test said "not on purpose" and the loop reported a fault.
      R47's own note says the field is cleared before the close; that held for the socket close but
      not for the DTLS close.
      **The fix.** `disconnect()` captures and clears `iceSocket` as its first step, then closes DTLS,
      stops the sender and closes the captured socket, in the same relative order as before. No
      other call order changes, and the retry path (`disconnect(false)`) takes the same ordering.
      **Tests.** `WhipClient.disconnect` needs a live ingest, so there is no unit test;
      `:whip:testDebugUnitTest` stays green. For the bench: stop a running WHIP stream and check the
      blackbox holds no `Receive loop failed` entry, and that a fault with the stream still running
      is still reported. Markers: `git grep -n "GPX R58"`.

- [x] R59 — each MPEG-TS recording file starts on a keyframe preceded by the codec headers
      (`gpxstream-app` issue #921; fork edit approved by Andy 2026-10-29)
      **What a person sees.** A file that begins in the middle of a group of pictures (every file
      after the first, and a first file started late) opened with undecodable delta frames, and its
      first decodable frame came one keyframe interval later: `PPS id out of range`, `SPS 0 does not
      exist`, a first good frame at about 1 s.
      **The cause.** In `Mpeg2TsMuxerRecordController.onWriteFrame`, a video frame in status `STARTED`
      went only to `getVideoInfo`, which reads the codec headers from a keyframe and moves the status
      to `RECORDING`. The keyframe itself was never written; the frames after it were, so the file held
      delta frames with nothing to decode from until the next keyframe. Upstream has the same flow.
      **The fix.** The keyframe that supplied the headers is written. A file also drops video frames,
      and audio, until its first keyframe, whichever path moved the status to `RECORDING` (the
      `setVideoFormat` path can do it before any keyframe); the packetizer puts the headers in front of
      that keyframe. `getVideoInfo` takes the keyframe verdict and size from the frame info. The
      parameter sets are picked by NAL type in the controller (`extractParameterSets`) for H.264 (SPS,
      PPS) and H.265 (VPS, SPS, PPS): `VideoEncoderHelper`'s extractors end the last set at the end of
      the buffer, so the H.264 PPS held the IDR slice, and in H.265 the stored SPS held the SPS and the
      PPS and the stored PPS held the IDR slice, which put an extra SPS and PPS ahead of the VPS in every
      keyframe. They also return types a plain JVM test cannot read. `setVideoFormat` still uses the
      helper on the encoder's csd-0.
      **MP4.** `AndroidMuxerRecordController` already waits for a keyframe in `STARTED` and writes it,
      so it needs no change.
      **Tests.** `Mpeg2TsMuxerRecordControllerTest` writes a real file and reads back the video NAL
      order (H.264: SPS, PPS, IDR, delta; H.265: VPS, SPS, PPS, IDR at each keyframe). Red before the
      change, on the old flow with the old extractor: `[1]` for H.264 (the file held only the delta
      frame) and `[33, 34, 32, 33, 34, 19, ...]` for H.265. Not covered off-device: the `setVideoFormat`
      path and the audio hold (`MediaFormat` is a stub). Markers: `git grep -n "GPX R59"`.

- [x] R60 — SRT stops judging inbound silence; the reading stays and a connect clears it
      (`gpxstream-app` issue #915; fork edit approved by Andy 2026-11-14, rulings 5 and 10)
      **Why.** The fork failed an SRT connection after 5.5 s without an inbound packet (R7) while the
      app's own watchdog judged the same silence by its own limit. Two layers decided one thing, and the
      fork's number could not follow the dashboard. The app now judges alone, so the fork's check goes.
      A removal, not a setter.
      **The change.** `SrtClient`: the call to `startInboundSilenceWatchdog()`, the function, its
      constants `inboundSilenceTimeoutMs` and `inboundSilenceTickMs` and the `inboundSilenceJob` field
      are gone. Kept: `lastInboundMs`, its updates, `getInboundSilenceMs()` and R49's clock. R7 now only
      exposes the reading, as R42 does for WHIP. New: `connect` zeroes `lastInboundMs` before it sets
      `isStreaming`, so the reading is -1 from connect start until that connection's handshake
      completes, never the previous connection's silence (WHIP's `disconnect` resets its tracker). During
      `reConnect`'s delay the old reading still climbs; the app never calls `reConnect` today.
      **What this removes.** A SRT connection whose server goes silent is no longer failed by the fork.
      Only the consumer's judgement of `getInboundSilenceMs()` ends it, plus the off-by-default
      `setServerSilenceTimeout` (stays off, audit open call 3). Do not ship this without the consumer's
      #915 change, or a silent link is not detected at all.
      **Tests.** `SrtInboundSilenceTest`, with a loopback UDP server standing in for the peer: after a
      completed handshake and 6 s of silence the client reports no failure and the reading is at least
      6 s; after a reconnect to an endpoint that never answers the reading is -1. Both fail on the code
      before the change (the old check reported "No response from server" at 5.5 s; the old reading
      stayed at the previous connection's 30 s). Markers: `git grep -n "GPX R60"`.

- [x] R61 — a WHIP stop is not reported as "Error send packet" (`gpxstream-app` issue #1096; fork
      edit approved by Andy 2026-11-23)
      **What a person sees.** Nothing on screen. The blackbox (flight recorder) held a
      `ConnectionFailed(reason=Error send packet, ClosedChannelException)` 6 ms after `StopPublish` on
      a deliberate stop, and the consumer reads that report in `Stopping` as the stop finishing and in
      `Connecting` or `Streaming` as a failure that starts a recovery, so it is never inert.
      **The cause.** `WhipSender.onRun` reports any exception from the send. A stop calls
      `BaseSender.stop()`, which clears `running` and then `stopImp()` closes the media socket under a
      write that is still in flight. That write throws `ClosedChannelException` and the error path
      reported it, because it did not look at `running`. R58 had already kept the receive loop quiet;
      the sender is the other reader of the same socket.
      **The fix.** The sender's error path returns quietly, with a log line, when `running` is already
      false. `stop()` clears `running` before it closes anything, so the mark is set before the close.
      A fault while `running` is true (for example `Network is unreachable` in a network cut) is still
      reported once, and the sender then sets `running` false itself, as before.
      **Not changed.** `RtmpSender`, `RtspSender`, `SrtSender` and `UdpSender` have the same error
      path, and `BaseSender.stop()` has the same order. The app reaches `SrtSender` and `RtmpSender`
      through `GenericTransport`, but their clients stop the sender (which cancels and joins its
      job) before they close the socket (`SrtClient.disconnect`, `RtmpClient.disconnect`), and
      `SrtSender.stopImp` and `RtmpSender.stopImp` close no socket, so a stop does not fail a live
      write there. `UdpSender` is the same, and the app does not use it. `RtspSender` over UDP
      shares the WHIP order (its `stopImp` closes the media sockets), so it has the same defect; the
      app does not use RTSP and it is left alone. A guard once in `BaseSender` was considered and
      not done, because the senders the app uses cannot hit it.
      **Not covered.** A stop that lands between `onConnectionSuccess` and `whipSender.start()`
      (`WhipClient.connect`, the lines after "dtls connected"): the sender then starts on the
      closed socket, `isStreaming` is already false, and the next `disconnect` skips
      `whipSender.stop()`. A separate defect, tracked as `gpxstream-app` issue #1097; no code for it
      in R61. R62 fixes it.
      **Tests.** `WhipSenderStopTest`, with a fake media socket: a stop while a write is in flight
      reports nothing; a send fault while running reports once. Revert check: the stop test fails
      without the fix (`NeverWantedButInvoked`) and passes with it; the fault test passes both ways.
      Markers: `git grep -n "GPX R61"`.

- [x] R62 — a stop between a WHIP connect and the sender start leaves no sender running
      (`gpxstream-app` issue #1097; fork fix approved by Andy 2026-11-23)
      **What a person sees.** Nothing on screen, and the bench could not reach it in 136 tries. After
      such a stop the app believes the stream is stopped while a sender runs on a socket the stop
      closed, and a second stop does not stop it. The next start cancels it, so it does not outlive
      a restart.
      **The cause.** `WhipClient.disconnect` reads `isStreaming` to decide whether to stop the
      sender, closes the socket, sets `isStreaming` false, and only then cancels the connect job. A
      connect job that has returned from `onConnectionSuccess` has no suspension point before
      `whipSender.start()`, so it runs on and starts the sender after the stop's guard has already
      run. `isStreaming` is then false, so no later stop touches the sender.
      **The fix.** `disconnect` stops the sender once more after the connect job has been cancelled
      and joined, whether or not the sender was running. `BaseSender.stop()` is safe on a sender
      that never started (no job, `stopImp` closes what is there) and on one the early guard already
      stopped (the socket closes are idempotent). The early guard stays, so a running sender still
      stops before the socket closes (R61's order). The retry path (`disconnect(false)`) shares the
      same tail, so the same line covers a retry's teardown.
      **Not changed.** The other clients and the connect job itself. The same connect-then-start
      window exists in `RtmpClient` (`onConnectionSuccess`, then `rtmpSender.start()`, the sender
      guard in its `disconnect`, the connect job joined later) and in `SrtClient` (same shape), and
      the app uses both. Separately, `WhipClient.disconnect()` that overlaps a new `connect()`
      (between `isStreaming = false` and the join of `job`) leaves the old connect job running with
      nothing holding it. These are tracked in `gpxstream-app` issue #1102: fixed in R63 and R64;
      R65 fixes the overlap.
      **Tests.** `WhipConnectStopRaceTest` drives the real `WhipClient` against a fake ingest (a
      local HTTP server for the offer, a UDP peer that answers the STUN checks, the fork's own
      `DtlsServerConnection` as the other end) and places the stop with the `ConnectChecker`: the
      connect job is held inside `onConnectionSuccess` and `disconnect()` inside `onDisconnect`
      (which runs after the sender-stop guard and before `job?.cancelAndJoin()`), then the connect
      job is released. Four tests: that case leaves no sender running and a second `disconnect()`
      is harmless; a stop while `onConnectionSuccess` is still running does not start the sender;
      a connect then a stop stops the running sender; a real connect error is reported once. Revert
      check: without the fix only the first test fails (`sender left running after the stop
      finished`); the other three pass both ways. The test skips itself on a machine with no
      non-loopback IPv4 address.
      Markers: `git grep -n "GPX R62"`.

- [x] R63 — a stop between an SRT connect and the sender start leaves no sender running
      (`gpxstream-app` issue #1102; fork fix approved by Andy 2026-11-23)
      **What a person sees.** Nothing on screen, and the bench cannot aim at it. The window is as wide
      as the Main-thread hop of `onConnectionSuccess` on the device (a real thread switch there; the
      tests' unconfined Main cannot model that ordering, so they hold the callback instead). After such a stop the app believes the stream is stopped while a sender runs
      on a socket the stop closed, and a second stop does not stop it. The next start cancels it.
      **The cause.** The same as R62, in `SrtClient`. `disconnect` reads `isStreaming` to decide whether
      to stop the sender, closes the socket, sets `isStreaming` false (and reports `onDisconnect`),
      and only then cancels and joins the connect job. A connect job that has returned from
      `onConnectionSuccess` has no suspension point before `srtSender.start()`, so it runs on and
      starts the sender after the guard has run. `isStreaming` is then false, so no later stop reaches it.
      **The fix.** `disconnect` stops the sender once more after the connect job has been cancelled and
      joined, whether or not it was running: `srtSender.stop(false)`. `BaseSender.stop()` is safe on a
      sender that never started and on one the early guard already stopped. It is not `stop(clear)`
      because `clear` drops the cached stream info and, for SRT, replaces the `Mpeg2TsService`; the
      guard has already applied `clear` to a sender it stopped, and a client that was never streaming
      must keep what the caller set. The early guard stays. The retry path (`disconnect(false)`)
      shares the tail.
      **Not changed.** The connect job itself, and the overlap of a new `connect()` with a stop
      (R65 fixes the overlap, and cancels the connect job at the top of a stop).
      **Tests.** `SrtConnectStopRaceTest` drives the real `SrtClient` against a loopback UDP server that
      answers the SRT handshake (the pattern of `SrtInboundSilenceTest`) and places the stop with the
      `ConnectChecker`, as `WhipConnectStopRaceTest` does. Four tests: the stop in the window leaves no
      sender running and a second `disconnect()` is harmless; a stop while `onConnectionSuccess` is
      still running does not start the sender; a connect then a stop stops the running sender; a
      connect error (a URL with no stream id) is reported once. Revert check: without the fix only the
      first test fails (`sender left running after the stop finished`); the other three pass both ways.
      Markers: `git grep -n "GPX R63"`.

- [x] R64 — a stop between an RTMP connect and the sender start leaves no sender running
      (`gpxstream-app` issue #1102; fork fix approved by Andy 2026-11-23)
      **What a person sees.** Nothing on screen; the bench cannot aim at it (the window is as wide as
      the Main-thread hop of `onConnectionSuccess` on the device). Same outcome as R63.
      **The cause.** The same as R62, in `RtmpClient`. The sender starts inside `handleMessages` on
      `onStatus NetStream.Publish.Start`: `onConnectionSuccess`, then `rtmpSender.socket = socket` and
      `rtmpSender.start()`, with no suspension point between them. `disconnect` closes the socket and
      sets `isStreaming` false before it joins the connect job.
      **The fix.** `disconnect` stops the sender once more after the connect job has been cancelled and
      joined: `rtmpSender.stop(false, unlockNeeded = { socket?.close() })`, the same unlock the early
      guard passes. Not `stop(clear)`, for the reason given in R63. The early guard stays.
      **The unlock always runs.** `BaseSender.stop()` calls `unlockNeeded` whenever
      `job?.cancelAndJoin()` does not return a value, and that includes a `job` that is already null.
      By the tail the guard has stopped and nulled the sender's job, so the tail stop always runs
      `socket?.close()` once more. For the direct TCP and TLS socket that is a second `close()` on a
      closed Java socket, which does nothing. For the tunnelled socket (`rtmpt`, `rtmpts`),
      `TcpTunneledSocket.close()` starts a thread that sends one more `close/<connectionId>` HTTP
      request; `connectionId` is reset to "" once the first close thread ends, so the extra request
      is either a duplicate close of the same id or a `close/` that the server rejects, and a failure
      is only logged (`Close request failed`). Harmless to the stream, and one stray HTTP request on a
      tunnelled stop. The app does not use the tunnelled schemes.
      **Not changed.** The connect job itself, and the overlap of a new `connect()` with a stop (R65
      fixes the overlap, and cancels the connect job at the top of a stop).
      **Tests.** `RtmpConnectStopRaceTest` drives the real `RtmpClient` against a fake ingest on a
      loopback TCP port: it does the RTMP handshake, and answers `connect` and `createStream` with
      `_result` and `publish` with `onStatus NetStream.Publish.Start`, built with the fork's own
      `Command` class and serialised through the test `FakeRtmpSocket`. The same four tests as R63
      (the connect error is a refused TCP connect). Revert check: without the fix only the first
      test fails; the other three pass both ways.
      Markers: `git grep -n "GPX R64"`.

- [x] R65 — a `connect()` that lands inside a stop is deferred, and a stop cancels a connect
      (`gpxstream-app` issue #1102; fork fix approved by Andy 2026-11-23)
      **What a person sees.** After a stop that overlapped a start, the client says it is streaming
      (`isStreaming` true) with nothing connecting and nothing sending, and every later `connect()` is
      ignored until a `disconnect()`. The consumer is told nothing. The natural trigger is a consumer
      that restarts from its `onDisconnect` callback, because `disconnect(true)` raises that callback
      inside the window.
      **Why it matters to the app.** The app's reducer starts the next connect straight after
      `Disconnected` when a stream is wanted again (`resolveStopping` in
      `core/stream/StreamLadderRules.kt`: `if (cleared.wantsStream) beginOrPrepare(...)`), so a stop
      followed at once by a start (a protocol swap, a restart after a stop) can land in this overlap.
      **The sequence (WhipClient; SrtClient and RtmpClient have the same shape, read, not run).**
      1. `disconnect(true)` runs: sender guard, close sockets, `isStreaming = false`, `onDisconnect`.
      2. A `connect()` arrives now (another thread, or the callback itself). `!isStreaming` lets it in:
         `isStreaming = true`, a second connect job is launched in the same `scope`, and the `job`
         field now holds the second job.
      3. `disconnect` goes on: `job?.cancelAndJoin()` reads the field, so it cancels and joins the
         second job only. The first job is never awaited.
      4. `whipSender.stop()`, then `scope.cancel()` ends the first job too, but not joined: the stop
         returns while a connect job still runs.
      5. `isStreaming` is true, `job` is null, nothing was reported, and the next `connect()` is
         refused by the same guard.
      **How long the window is.** It runs from `isStreaming = false` to the line that replaces the
      scope (`scope = CoroutineScope(...)`), the last line of `disconnect`, not only to the join. A
      `connect()` after `job = null` and before that line launches on a scope that is about to be
      cancelled: it dies silently and leaves `isStreaming` true, the same end state. A cancelled
      second job also leaves the media socket it opened open (SRT: `socket = SrtSocket(...)` in the
      connect job; RTMP: `establishConnection`; WHIP: `iceSocket`) until the next `disconnect()`
      closes the field.
      **Same shape in the other clients.** `SrtClient` and `RtmpClient` have the same guard on
      `connect` (`!isStreaming || isRetry`), the same `job` field overwrite and the same scope
      replacement as the last line of `disconnect`. The SRT and RTMP connect job is also the read
      loop of the live stream, so it stays alive for the whole connection.
      **The design that was weighed (kept for the reasoning).** Options A to D below were laid out
      for Andy, who ruled on 2026-11-23: a connect during a stop is deferred (D, deferral), a stop
      cancels a running connect at the very top (the stop always wins), and the retry path is
      covered. What was built is under "The fix".
      **Options.**
      - A. Join every connect job, not the one in the field: cancel and join the scope's own job
        (`scope.coroutineContext.job.cancelAndJoin()`) in place of `job?.cancelAndJoin()`. One line, no
        new state. It removes the unawaited job and the narrow sender start. It does not touch the
        stuck `isStreaming`: the second job is still cancelled silently. The join must wait for every
        child job and cap the wait (`withTimeoutOrNull`, as `BaseSender.stop` does), so a connect job
        stuck in a blocking call cannot hang the stop.
      - B. A generation counter. `disconnect` increments it first. A connect job reads it when it
        starts and checks it before each write to shared state (`isStreaming`, `iceSocket`,
        `dtlsConnection`, `whipSender.start()`), and a job of an older generation ends quietly.
        Needs no lock and cannot deadlock, and it is the one that works with R62's no-suspension
        window, but each check is a check-then-act, so it narrows the race, and A is still needed to
        make the end of the stop wait for the jobs.
      - C. A lock (a `Mutex`) around connect's start and teardown. Closes the race only if `connect`
        takes it, and `connect` is a plain function called from the main thread and from
        `onDisconnect`: taking a suspending lock there means `runBlocking` on the main thread while
        teardown holds the lock and waits for `onMainThread { onDisconnect }`, which is a deadlock;
        launching the lock-taking into a coroutine makes `isStreaming` lag the call. The existing
        field `mutex` is an unrelated SPS gate.
      - D. Refuse or defer a `connect()` that arrives while a stop is running: a `stopping` flag set
        synchronously in `disconnect()` before its coroutine is launched and cleared at the end of the
        teardown. Refused: report it with `onConnectionFailed`. Deferred: remember the url and run it
        after the teardown. This is the part that fixes the stuck `isStreaming`.
      **Risks.** Retry path: `reConnect` runs `disconnect(false)` then `connect(url, true)` on
      `scopeRetry`, and `isRetry = true` skips the `!isStreaming` guard, so a retry's connect can also
      overlap a user stop; `disconnect(true)` cancels and joins `jobRetry`, so the flag in D and the
      generation in B must be raised before that join, and a connect with `isRetry` must obey them.
      Two `disconnect()` calls each launch their own coroutine and can interleave, which is a third
      overlap this design also covers if teardown is serialised. `onMainThread` is `withContext(Main)`:
      nothing that waits for a lock may run on Main while teardown holds it.
      **Recommendation.** A and B together, plus D with deferral. A is the one-line root fix for the
      unawaited job and costs nothing. B stops a stale job from writing shared state. D is what the
      consumer sees: a start that arrives during a stop runs after it, instead of being swallowed.
      Not C: a lock buys little over B and brings the main-thread deadlock risk.
      **The fix (all three clients; `ConnectGate` in `common` holds the shared state).**
      - *Stopping state.* `disconnect()` calls `ConnectGate.beginStop()` before it launches its
        coroutine: a stop count (not a flag, so a second stop ending cannot clear the first), the
        generation raised, a deferred connect dropped. The state sits behind one plain monitor
        (`synchronized`), never held across a suspension, a callback or a join, so it cannot
        deadlock with the main-thread hop of `onConnectionStarted` and `onDisconnect`.
      - *Deferral.* `connect()` checks "stopping" before `isStreaming` (`isStreaming` is still true
        until the teardown clears it, so the old order dropped the call). While stopping it
        remembers the url, the latest wins, and returns. The teardown's last step starts the
        remembered connect through the normal path (`connectLocked`, inside the monitor, so a
        `connect()` at that moment cannot slip in between): `onConnectionStarted`, then the result.
        A `disconnect()` that arrives while a connect is deferred drops it (the stop wins).
        `isStreaming` is false from the deferred `connect()` until the deferred connect starts.
      - *Cancel at the top.* `disconnect()` cancels the connect scope and the retry scope at once,
        before the teardown coroutine runs; the teardown cancels the connect scope again at its
        top. A connect held in `onConnectionSuccess` is cancelled before it can start the sender.
      - *Join every job, capped.* The old `job?.cancelAndJoin()` is replaced by a join of the
        scope's own job (every child), capped at `ConnectGate.CONNECT_JOIN_TIMEOUT_MS` (1 s, as
        `BaseSender.stop` waits for its job; not a dashboard setting). The R62 to R64 tail sender
        stop stays.
      - *Generation.* A connect job reads the generation when it starts. It checks it before it
        clears `isStreaming`, before it publishes its media socket (`iceSocket`, `socket`) and its
        DTLS connection, and before it starts the sender; a job of an older generation ends quietly
        and closes the socket it opened. A cancelled or stale job also closes its own socket on the
        way out. SRT and RTMP read loops end on the job's own scope, not on the `scope` field the
        stop replaces, and a cancelled loop reports no read failure.
      - *One teardown at a time.* The teardown takes a `Mutex` (`teardownLock`) that only coroutines
        on IO take, never a caller of `connect()`, so nothing on Main waits for it. The body runs
        under `NonCancellable`, and the scope replacement and the end of the stop are in a
        `finally`, so a throw cannot leave the client stopping forever.
      - *Retry path.* `reConnect` while stopping does nothing; a retry's `connect(url, true)` that
        lands while stopping is dropped, not deferred (a deferred retry would restart a stream the
        user just stopped); a user stop cancels the retry scope when it begins and joins it
        (capped) before it ends. A retry's own teardown (`disconnect(false)`) is not a stop and
        does not count as stopping.
      **What the app sees.** `connect()` and `disconnect()` keep their signatures. A `connect()` during
      a stop returns at once with `isStreaming` still false, and the connection starts when the
      stop ends, raising `onConnectionStarted` once then. A stop raises `onDisconnect` once. A stop
      no longer reports a failure from the read loop that the stop itself ended. A connect error
      is reported once as before. A deferred connect can be cancelled only by another
      `disconnect()`. The reducer's pattern (the next connect straight after
      `Disconnected`, from inside `onDisconnect`) now streams.
      **Not changed.** `WhipClient.commandsManager.clear()` still drops the SPS and PPS at a stop, so
      a deferred WHIP connect with video finds no SPS if the encoder supplied it before the
      teardown reached that line, and waits 5 s then fails with "sps or pps is null". The WHIP
      tests use audio only and cannot see it; it is an open question for `gpxstream-app` issue
      #1102 (put to Andy in the PR report). The other senders (UDP, RTSP) are also unchanged.
      **Known limit.** A connect job blocked in a call that ignores cancellation (WHIP's offer
      request, `Requests.makeRequest`, which can take longer than the 1 s wait) is released by the
      capped join and ends quietly when it returns, but the offer call has already written the
      shared `commandsManager` (`certificate`, `localSdpInfo`, `remoteSdpInfo`, `sessionUrl`) by
      then, and a connect that started in the meantime sees those values. The generation keeps such
      a job from touching `isStreaming`, the sockets and the sender, not the command state.
      **Tests.** The three `*ConnectStopRaceTest` files, fifteen each, written first and run
      against the code before the fix (scratch worktree, no fix): WHIP 10, SRT 11 and RTMP 9 of
      the fifteen failed. They cover: a connect during a stop is deferred and then streams (the
      first connection's socket closed, the second open); two connects, the latest runs; a
      deferred connect then a stop starts nothing; a connect from inside `onDisconnect`;
      `disconnect()` then `connect()` back to back with no gate; a connect job that outlives the
      stop's capped wait writes nothing and the next connect keeps streaming; two `disconnect()`
      calls do not interleave; a retry stops and connects again; a user stop during a retry's
      backoff cancels the retry connect; a `reConnect` during a stop does not start; a retry's
      `connect(url, true)` during a stop is dropped. Green without the fix, so they pin behaviour
      that must not regress and are not evidence of the fix: a stop while `onConnectionSuccess`
      is still running; a retry stops and connects again; a real connect error is reported once;
      a user stop during a retry's backoff; and in WHIP and RTMP a connect then a stop. RTMP also
      passes "a deferred connect then a disconnect" without the fix. The R62 to R64 tests changed in what they prove: the stop now cancels the
      connect job before the guard, so the first test no longer drives the job past the sender
      guard to the tail stop (that interval no longer exists: it asserts the job is cancelled and
      never starts a sender); the tail stop is kept as a cheap safety net and has no deterministic
      test. The WHIP fake ingest now serves a second session, and the RTMP fake ingest accepts more
      than one connection. The window after the join and before the scope is replaced lasts
      microseconds and no gate can place a `connect()` in it; the stopping state, held until the scope
      is replaced, is what closes it, and the back-to-back test exercises the path.
      Markers: `git grep -n "GPX R65"`.

- [x] R66 — a caller-held stream timestamp origin (`StreamBase.setTimestampOrigin`)
      (`gpxstream-app` issue #1169; fork change approved by Andy 2026-11-25, for this issue)
      **What a viewer may see.** With no recording running, `stopStream` stops the encoders, and the
      next start counted timestamps from itself, so they began again near zero after a reconnect or a
      stop and start. A restream packager can read that as a jump backwards. Whether it causes the
      looping the consumer saw through Cloudflare is not established.
      **Change.** `startSources` takes its start timestamp from `StreamClock`: the origin when one is
      set, otherwise now. One value reaches the stream video, record video and audio encoders. The
      caller holds it, so a new `StreamBase` given the same value carries on, which is what R9's
      `forceContinuousTs` cannot do (its baseline lives in the encoder object). No sender or record
      controller changed. R9's flag stays and nothing in `StreamBase` calls it.
      **Video encoder (approved by Andy 2026-11-25 as part of R66).** `setTimestampOrigin` also tells
      both video encoders an origin is held (`VideoEncoder.setTimestampOriginHeld`). With no origin
      the rebase is unchanged.
      **The rebase.** `rebaseSurfacePts` (R31) took a surface stamp as on the shared clock only
      within 1 s of now, and otherwise counted from that frame. With an origin, a first output more
      than 1 s late then started the video at zero while the audio counted from the origin, apart by
      the origin's age, on the stream and in a recording (one start value is subtracted from both
      tracks). With an origin held, a stamp from 1 s before the origin to 1 s after now is on the
      shared clock. A stamp outside that still counts from its first frame. The window is as wide as
      the origin's age, so a surface fed on another clock that fell inside it would be offset from the
      audio; this consumer's frames come from the GL path, stamped on `TimeUtils`' clock. The margin
      is `SHARED_CLOCK_MARGIN_US`, upstream's 1 s.
      **The codec-config buffer (a fault that was there before R66; approved by Andy 2026-11-25).**
      With or without an origin, `StreamBase` now sends a video buffer that is codec configuration
      and not a keyframe to neither a sender nor the record controller (`isCodecConfigOnly`).
      **How it reached them.** `VideoEncoder.checkBuffer` does not filter
      `BUFFER_FLAG_CODEC_CONFIG`, and nothing after it did. The encoder's own crash recovery
      (`BaseEncoder.reloadCodec` to `reset()` to `restart()`) restarts it while a sender and a
      recording run. The restart keeps the rebase reference and clears the monotonic check, so a
      config buffer the codec stamps 0 rebases to 0 and passes: WHIP and RTSP packetize its
      parameter sets, SRT writes it as a PES, and the MPEG-TS recorder writes it into a file that has
      its first keyframe, at time 0. RTMP stamps a sequence header with it only where that header has
      not been sent. On a start or a reconnect it also reaches a sender that connected before it came
      out. Not observed: what the device's codec emits after such a restart, which does not attach
      the new input surface to the graphics.
      **Nothing StreamBase feeds relies on it**, read from code. The RTMP, SRT, WHIP, RTSP and UDP
      packetizers take the parameter sets from `onVideoInfo`, which `formatChanged` and
      `checkBuffer`'s own extraction call before this filter. The MPEG-TS and FLV record controllers
      read them from `setVideoFormat` or from a keyframe. The MP4 and WebM ones add their video track
      from the negotiated format. The AAC one takes no video.
      **Why not in `VideoEncoder`.** `BufferVideoSource` hands every encoder output to a decoder that
      is given no parameter sets any other way, so there the buffer may be needed. It and the legacy
      `Camera*Base`, `DisplayBase` and `FromFileBase` paths are unchanged.
      **Not carried.** A new origin, which for a consumer that takes one per process means after a
      process restart.
      **Recordings.** `AsyncBaseRecordController` counts each file from the first frame it is given,
      so a file still starts at zero.
      **Large timestamps.** A timestamp is the time since the origin, off-air time included. Read in
      code, not run against a receiver: RTMP writes the extended field from `0xffffff` ms (about
      4.66 h), on every chunk type; RTP keeps the low 32 bits (about 13.3 h at 90 kHz, 24.9 h at
      48 kHz) in both the packets and the sender reports; MPEG-TS PTS is taken modulo 2^33 (about
      26.5 h; the PCR was already on the raw device clock).
      **Accepted limit (Andy, 2026-11-25: nothing would run for 25 continuous days).** RTMP
      `Video.kt` and `Audio.kt` narrow the millisecond value with `toInt()`, which goes negative at
      about 24.8 days of origin age; `RtmpHeader.writeHeader` then writes no extended field and the
      value on the wire is wrong. No fork edit is made for it.
      **Caller's rule.** The origin is set before the first start and not raised afterwards, and is
      not stored across a reboot (the KDoc of `setTimestampOrigin`).
      **Tests.** `StreamClockContinuityTest` runs the clock and the real `AudioEncoder.calculatePts`;
      against a clock that ignores the origin, 3 of its 5 tests failed. `StreamBaseTimestampOriginTest`
      runs the real `startStream` and `stopStream` with no recording, on a Mockito instance built
      without the constructor (new test dependency of `library`: mockito-kotlin, already used by
      `rtmp`), and fails when `startSources` takes "now" again. `VideoEncoderTimestampOriginTest`
      drives the real `VideoEncoder.checkBuffer` with Surface input, with and without an origin; before
      the video change, its late-output case gave 0 for an hour after the origin.
      `StreamBaseCodecConfigTest` runs `StreamBase`'s two video callbacks; before the filter, its two
      config-buffer cases failed. Interruptions, tests only, each seen to fail with its behaviour
      broken unless said: a reconnect with a recording rolling starts no encoder again
      (`StreamBaseTimestampOriginTest`, not broken to check); the two scoped re-prepares stop with
      `stop(false)` (same file; the stream one broken); a restart's `stop(false)` and `start(false)`
      keep the video and audio start timestamp (`VideoEncoderTimestampOriginTest`,
      `AudioRestartStreamClockTest`; `restart()` itself needs a real MediaCodec); the drawn frame's
      stamp stays within the drift bound of the clock and does not go back over a camera on another
      time base or forced draws (`GlTimestampStreamClockTest`); a muted microphone's frames are
      stamped on the clock (`MutedFrameStreamClockTest`, not broken to check). Large values, tests only: `LargeTimestampTest` (RTMP chunk headers
      either side of the extended field and at 72 h; this module's reader keeps no media body, so
      the body is checked from the bytes), `RtpTimestampWrapTest` (both wraps, 72 h, and a sender
      report past the wrap) and `PesTimestampWrapTest` (the 33-bit wrap and 72 h). They show what the
      code writes, not what a receiver does with it. Not bench-verified.
      Markers: `git grep -n "GPX R66"`.

- [x] R67 — merge of upstream `pedro/master` @ `5dcb864ca` (11 non-merge commits past R52's
      `f1bbda7ca`). Assessment: `.claude/upstream-sync-2026-11-28-analysis.md`.
      **What arrives.** The record muxer job starts after `startRecordImp`, with AAC, MP4 and WebM
      muxer fixes (`2a28e943f`); the GL executor is swapped under `sync` and `ForceRenderer` no
      longer leaves an old loop drawing (`a9d97bf5f`); an `ArrayList` copy for the multi-preview
      snapshot (`ee323345f`); `UrlParser.getAppName()` keeps empty path segments (`ef72868b3`);
      `Camera2Source` pause/resume repeating, capture template and request customizer
      (`259309b77`, `1279e8b80`, merge fix `c37420ae4`); BouncyCastle 1.86, Kotlin 2.4.20,
      media3-inspector 1.11.1 and version 2.8.2 (`dfaeec875`, `fe7d8bcfa`, `b713d9bc4`,
      `dffd9570d`).
      **Conflicts and how each resolved.**
      - `AsyncBaseRecordController.start`: took upstream, so the muxer job is launched by
        `startMuxerJob()` after `startRecordImp`. R12's two reset lines stay in `start()`, ahead of
        `startRecordImp`, where the MPEG-TS muxer counts its PSI bytes.
      - `GlStreamInterface.stopLocked`: kept R16's shutdown-and-await body under upstream's
        take-and-null of the executor under `sync`, and dropped the later `this.executor = null`.
        The R16 comment now says so.
      **Per-item outcome.** No item retires.
      | Item | Outcome |
      |---|---|
      | R12, R29 | kept; upstream has no byte count or rollover, and its change does not bound the join |
      | R5, R11, R16, R32, R34, R41, R45, R50, R51, R54, R55, R56 (`GlStreamInterface`) | kept; upstream's `sync` guards frame submit against the executor swap, which neither R45 (serializes start and stop) nor R16 (waits for the release) covers |
      | R5, R11, R41, R54, R56 (`OpenGlView`) | kept; auto-merged |
      | R23, R25, R36, R37, R38, R41 (`Camera2ApiManager`) | kept; auto-merged |
      | every other item | file not touched by upstream's range; unchanged |
      **Marker check.** 436 marker lines before and after. The one inventory difference is the
      reworded first line of R12's reset comment. Every `.kt` and `.java` file that differs from
      `pedro/master` carries a marker.
      **Verification.** With R68 merged in, `gradlew clean assembleDebug test --continue` on the
      Windows build machine passed: 490 tests, 0 failures, 0 skipped. Without R68,
      `WhipConnectStopRaceTest` fails there (see R68). Not bench-verified; the watch items are in the
      policy file's "Verification status".

- [x] R68 — the Ktor UDP socket reports a datagram's sender as a numeric address (fork edit approved
      by Andy 2026-11-28)
      **The bug.** `UdpStreamSocketKtor.readPacket` filled `UdpPacket.host` from Ktor's
      `InetSocketAddress.hostname`, which can be a reverse-resolved name. R53's
      `PeerAddress.isSameHost` does not accept a name as the host of an IP peer, so
      `readFrom(peerHost)` dropped the datagram. On the Windows build machine the host was
      `ANDY-DESKTOP` where the filter expected `192.168.86.239`, and `WhipConnectStopRaceTest` got
      no STUN success. Inferred, not observed on a device: a media server address that
      reverse-resolves to a name would stop a WHIP connect on the Ktor socket, which is the default.
      **The fix.** The host is the numeric text of the sender's `InetAddress`, through
      `addressToString()`, which `UdpStreamSocketJava` uses for the same field. R53's filter is
      unchanged. `getLocalHost` is unchanged.
      **Tests.** `UdpStreamSocketSenderHostTest` sends a datagram to each UDP socket implementation
      from a local IPv4 address that resolves to a name. Before the change the Ktor case failed
      (`expected:<[192.168.86.239]> but was:<[ANDY-DESKTOP]>`) and the Java case passed. On a machine
      with no such address both cases are skipped. `gradlew clean assembleDebug test --continue` on
      the Windows build machine passed: 475 tests, 0 failures, 0 skipped. Not bench-verified. For the
      bench: a WHIP publish to the Millicast ingest.
      Markers: `git grep -n "GPX R68"`.

- [x] R69 — an encoder that restarts itself gets a picture again (gpxstream-app #1178; fork edits
      approved by Andy 2026-11-26 through 2026-12-03; design `gpxstream-app`
      `docs/design/1178_encoder_self_restart.md`, Part 2)
      **The bug.** `BaseEncoder.reloadCodec` restarted a crashed video encoder on the codec's own
      thread. The restart made a new input surface and nothing gave it to the graphics layer, which
      kept drawing into the released one. It was reproduced on the consumer's bench PDT on
      2026-11-28 with a forced crash: no picture until the stream or recording was stopped, and with
      a recording running a stream could not reconnect (`sps or pps is null`). The restart also held
      no lock, and a `codec.start()` that threw there was uncaught.
      **What changed, each with its reason.**
      1. *Hand-off* (`BaseEncoder`, new `EncoderRecoveryOwner` and `EncoderFault`). With an owner,
         the codec thread only reports the fault. A thread that waits for `lifecycleLock` there would
         stall a stop that holds the lock and joins it. Faults of one codec count once while its
         recovery is pending. With no owner, restart and stop behave as upstream.
      2. *Owner* (`StreamBase`). A recovery thread takes `lifecycleLock`, drops out if the sources
         are down or the encoder was stopped since the fault, then removes the surface, calls
         `reset()` and adds the new surface. Anything thrown is caught, and the encoder is left
         stopped with its surface removed.
      3. *Tries.* The 3 tries in 30 s stay as upstream's named constants; they are not settings. With
         an owner, a recoverable `CodecException` spends one too.
      4. *One lock.* `prepareVideo`, `prepareAudio`, `resetVideoEncoder`, `resetAudioEncoder`,
         `applyVideoRecCodec` and `release()`'s teardown now run under `lifecycleLock`.
         `startPreview` and `stopPreview` stay outside it.
      5. *The codec's own error report* (`MediaCodec.Callback.onError`) goes into the same recovery
         unless it is transient. Before, nothing restarted.
      6. *Report.* `StreamBase.setEncoderRecoveryListener` names the encoder (stream video, record
         video, audio), the outcome (restarted, restart failed, gave up) and the cause. The older
         error callback cannot, because both video encoders report `VIDEO_CODEC`.
      7. *Safe callers* (`VideoEncoder`). `requestKeyframe` and `setVideoBitrateOnFly` read the codec
         and parameter sets once, because a recovery clears them on another thread.
      8. *Bitrate.* One set while the encoder is stopped is kept. A replay (`reset()`, the no-arg and
         profile-level prepares) no longer writes the stored bitrate back. `onCodecStarted` applies the
         stored value after each start, and one lock makes the last apply carry the latest value.
      9. *Crashed codec.* `stop()` releases a codec whose `stop()` threw. Before, it was dropped
         unreleased, which may keep the hardware encoder from its replacement (inferred).
      10. *Attach* (`GlStreamInterface`). A failed encoder surface attach is logged. The task's
          result is not read, so it was silent.
      **Limits.** "Restarted" does not prove pictures reach the new surface: the graphics thread
      attaches it later. Creating a codec inside the lock can hang if the codec service is wedged,
      and stops then wait behind it. After a recovery whose prepare answered false, the audio
      encoder's timestamp baseline is reset by its prepare's own `stop()`; R70 keeps it for the video
      encoders. The tries are re-armed by `start(long)` and not by `restart()`,
      so an in-place re-prepare after a give-up starts with them spent. A stop that overlaps a
      recovery can be reported as restart failed (by reading, not run).
      **Tests.** `StreamBaseEncoderRecoveryTest`, its first version written against an API with no
      behaviour: 21 tests failed there. The tests stand in for `reset()`, so no test runs a real
      restart. `gradlew clean assembleDebug test --continue` on the Windows build
      machine passed: 517 tests, 0 failures, 0 skipped. A real codec crash, the recoverable branch and
      the codec's error report are covered by unit tests only. Not bench-verified. For the bench: the
      consumer's forced-crash rows (stream and record encoder, with and without a recording), four
      crashes close together, and a crash followed at once by a stream stop.
      Markers: `git grep -n "GPX R69"`.

- [x] R70 — a video restart whose prepare throws keeps the timestamp baseline (gpxstream-app #1178,
      its design's D-S6a; fork edits approved by Andy through 2026-12-03)
      **The bug (by reading, not seen on a device).** `VideoEncoder.prepareStored`'s catch called
      `stop()`, which zeroes `presentTimeUs`. A restart (`reset()`) or a scoped re-prepare that threw
      there lost the baseline both video encoders share with the audio encoder. An encoder that had put
      out no frame since its last full start would then count its next video from about zero while the
      audio counted from the origin (with surface input, the only input the consumer uses).
      **What changed.** The catch calls `stop(false)`, as R9 does elsewhere. `prepareStored` serves
      four callers: `reset()` and the three public prepares. Each public prepare runs `stop()` first when the
      encoder is prepared, which this does not change. A later full start sets `presentTimeUs` again
      unless R9's continuous mode is on.
      **Not changed.** `AudioEncoder.prepareAudioEncoder`'s catch still calls `stop()`. The consumer is
      designed to answer an audio give-up with a full engine rebuild (gpxstream-app #1178, D12, ruled;
      not built yet).
      **Tests.** `VideoEncoderTimestampOriginTest`, "a restart whose prepare throws keeps the
      baseline": red on `f165c2fdf`, green with the fix. It drives the real `reset()` with a codec
      create that throws. Not bench-verified; nothing makes the PDT's prepare throw on demand.
      `gradlew clean assembleDebug test --continue` on the Windows build machine: one failure,
      `WhipConnectStopRaceTest` "a retry connect that lands inside a stop is dropped" (a timing test in
      `whip`, which this change does not touch); `:whip:testDebugUnitTest --rerun-tasks` on its own then
      passed.
      Marker: `git grep -n "GPX R70"`.

- [x] R71 — the MPEG-TS reference clock is on the media clock (gpxstream-app #1175; fork edits
      approved by Andy through 2026-12-03; design `gpxstream-app` `docs/design/1175_ts_clock.md`,
      design A, ruled by Andy 2026-11-29)
      **The bug.** `MpegTsPacketizer` took the PCR from the time since the device booted, while each
      PTS counted from the app's start (live) or the file's start (recordings). In a captured SRT
      stream every PTS was about 20 hours behind the PCR. It also wrote a PCR on every audio frame, on
      the audio PID, which is not the PCR PID the PMT names.
      **What changed, each with its reason.**
      1. *Clock* (`MpegTsPacketizer`). A packet's PCR is the timestamp of the frame it starts.
      2. *Lead* (`Pes`). Each PTS is written 700 ms after the frame's timestamp
         (`PRESENTATION_LEAD_US`, a named constant), so sound written up to 648 ms behind its
         picture still arrives before its time, and the gap stays under the 1 s limit of
         ISO/IEC 13818-1.
      3. *PID* (`MpegTsPacketizer`, `PsiManager.getPcrPid`). The PCR goes on the PCR PID that the
         PMT names: the video PID, or the audio PID in an audio-only file.
      4. *Never backwards.* A frame stamped below the last PCR repeats the last PCR. `reset()` clears it.
      **Limits.** The PCR rides on pictures, so while the picture stops and sound goes on, sound
      soon sits more than 1 s after the last PCR (ruled a recorded limit, the design's C3 A). A
      receiver that paces by the PCR may add up to 700 ms of delay. B-frames would be hidden by
      step 4; the consumer's encoder is asked for none.
      **Tests.** `Mpeg2TsClockTest` and one new `Mpeg2TsMuxerRecordControllerTest` test. As first
      written, five of the six clock tests and the recording test failed on the old code; the
      never-backwards test passed there, because the JVM's clock reads 0. It now checks the exact
      values, which the old code cannot give (by reading). `PesTest` and `PesTimestampWrapTest` carry
      the new bytes. `gradlew clean assembleDebug test --continue` on the Windows build machine passed:
      525 tests, 0 failures, 0 skipped. Two earlier runs on the way each had one failure,
      `SrtSenderTest` with `Dispatchers.Main was accessed`. Cause not found. By reading, the bitrate
      count does not reach `Dispatchers.Main` (`BitrateManager` posts through `onMainThreadHandler`,
      which runs inline in a JVM test); the one `Dispatchers.Main` call on the sender's path is the
      send-error branch of `SrtSender.onRun`, which this change does not touch.
      Not bench-verified.
      `UdpSender` uses the same packet classes, so UDP MPEG-TS output has the same clock; the consumer
      does not use UDP.
      Markers: `git grep -n "GPX R71"`.

- [x] R72 — the first video of each connection is a keyframe (gpxstream-app #1171; design
      `docs/design/1171_first_video_keyframe.md` there; fork edit approved by Andy)
      **The bug (seen at a receiver for SRT with a recording and for RTMP; WHIP not checked).** A
      sender takes whatever frame comes first after `start()`. A keyframe the encoder puts out during
      the handshake is thrown away, so a connection can begin with delta frames, and with audio ahead
      of any picture.
      **What changed.** `BaseSender` arms a hold in `start()`, together with the queue clear. While it
      holds, delta frames and audio are discarded without counting as drops. It ends when the queue
      accepts a keyframe the packetizer can send (`canSendVideo`: the SRT and RTMP H264 and H265
      packetizers need their parameter sets). Audio stamped before that keyframe by less than the
      limit is discarded until the first audio frame that passes. If held video frames span 2 s
      (`HOLD_LIMIT_US`, measured on their own timestamps), video and audio flow as they come, with
      no audio filter. Frames held while the sender cannot send video do not count towards it, so
      sets that arrive late still leave the whole limit for a keyframe. A sender with video off (`sendsVideo`) holds nothing, and a sender
      whose `start()` never ran is not armed. The request set by `setKeyframeRequest` runs once per
      `start()`, after
      `running = true` and before the send loop, with a `RuntimeException` guard. `SrtClient`,
      `RtmpClient` and `WhipClient` expose it, and `GenericTransport` (SRT, RTMP) and `WhipTransport`
      connect it to `StreamClientListener.onRequestKeyframe`. RTSP, UDP and the non-transport stream
      classes are not connected: their video waits for a scheduled keyframe or the limit.
      **Log lines** (logcat): `First keyframe after holding N video frames (M ms)`, `No keyframe
      within M ms, sending video without one (N frames held)`, `Keyframe request at sender start
      failed: <reason>`. N counts the frames held since `start()`; M in the first line is the span from the
      first video frame held to the keyframe (R75; before it was the span of the limit's measurement, which
      restarts after frames the sender could not send, so it could read 0).
      **Tests.** `BaseSenderTest`, `SrtSenderTest`, `RtmpSenderHoldTest`, `WhipSenderHoldTest` and
      `TransportConstructionTest`. `WhipSenderHoldTest` reads the packets a `WhipSender` writes with
      no SRTP keys set: SPS, PPS and the keyframe go first, with no sound ahead of them. With the WHIP
      sender's hold turned off it failed: sound and a delta frame went out first. It does not cover
      SRTP, a real encoder's frames and stamps, or what a server relays. The first two hold tests were red on `f165c2fdf`, whose `common`
      module is the same as at this change's base `ab2565857`
      (`expected:<2> but was:<1>`, `expected:<2> but was:<4>`). `WhipSenderStopTest` sends only
      audio, so its sender now has video off. A test forces a frame being queued while `start()`
      waits to clear; no test forces one that arrives after the clear and before `running` is set (R75 adds one).
      `gradlew clean assembleDebug test --continue` on the Windows build machine
      passed: 539 tests, 0 failures, 0 skipped. `SrtInboundSilenceTest` now waits in its tearDown for
      the client's stop to end: a late callback after `resetMain` failed the slower R72 hold test in
      `SrtSenderTest`. Earlier full and repeat runs of this change had two different
      `WhipConnectStopRaceTest` timing tests each fail once. Not bench-verified: the consumer's design
      lists the PDT checks. With R71 merged into this branch, the same command passed: 546 tests,
      0 failures, 0 skipped. `WhipSenderHoldTest` is later than the build the PDT ran; it and this
      record are what it adds. With it, the same command passed: 547 tests, 0 failures, 0 skipped.
      Marker: `git grep -n "GPX R72"`.

- [x] R73 — the live microphone record's timestamp is exposed (gpxstream-app #1167; fork edit approved by
      Andy 2026-11-26, "Yes, build it"; design `gpxstream-app` `docs/design/1167_audio_capture_timing.md`,
      section 1)
      **Why.** Sound the platform does not deliver while it rebuilds a capture leaves no trace in the
      PCM. Under Opus the encoder stamps by counting samples, so the sound ends up ahead of the picture.
      `AudioRecord.getTimestamp` says when a sample position was captured, which shows the loss.
      **What changed.** `MicrophoneManager.getTimestamp` and `MicrophoneSource.getTimestamp` forward to the
      live record. With no record (none created, stopped, or internal-audio mode) they answer
      `ERROR_INVALID_OPERATION`. They catch nothing: a record released by a `stop()` whose 200 ms wait timed
      out throws. Neither is `synchronized`, because `stop()` holds that lock while it waits for the
      capture thread, which is the thread meant to call them. Nothing in the fork calls them.
      **Tests.** `MicrophoneTimestampTest`: 6 tests, with a test subclass of `AudioRecord`. Not
      bench-verified. For the bench: the consumer's #1167 retest.
      With R71 and R72 merged into this branch, `gradlew clean assembleDebug test --continue` on the
      Windows build machine passed: 553 tests, 0 failures, 0 skipped. With R74 and R75 merged in as well,
      `gradlew testDebugUnitTest test --continue` on a Mac ran 563 tests with 16 failures: the two
      `UdpStreamSocketSenderHostTest` tests and the `WhipConnectStopRaceTest` tests, which also fail on
      `gpx-alpha1` without R73 on that Mac. `MicrophoneTimestampTest` passed.
      Markers: `git grep -n "GPX R73"`.

- [x] R74 — a stream with no audio source starts, and a failed start can be retried (gpxstream-app
      #1233; fork edit covered by Andy's approval of fork edits through 2026-12-03). R73 is the
      microphone-timestamp change on its own branch (RootEncoder PR #26).
      **The bug.** The app says "no audio" by giving `StreamBase` a `NoAudioSource` and never calling
      `prepareAudio`. `startSources()` still called `audioEncoder.start`, and `BaseEncoder.start(long)`
      throws `AudioEncoder not prepared yet` for an encoder that was never prepared, so the stream
      never connected and neither did a recording. The same function's failure cleanup stops every
      encoder, which marks each one unprepared, and `stopStream()` (the only place that prepares them
      again) does not run for a stream that failed to start. Every retry then failed on
      `VideoEncoder not prepared yet`.
      **What changed.** `StreamBase.audioRequested` is false when the audio source is a
      `NoAudioSource`, the same fact `startRecord` reads to choose its tracks. `startSources()` starts
      the audio encoder only when it is true, and `prepareEncoders()` re-prepares it only when it is
      true, so the encoder's default 32 kHz values are never prepared for a stream that asked for no
      audio. A caller that asked for audio and did not prepare it still gets the encoder's own
      `not prepared yet`. When `startSources()` fails, its cleanup now ends with `prepareEncoders()`,
      so the encoders are prepared again for the retry, but only those that were prepared before the
      start: an encoder nobody prepared is not prepared with its defaults, and keeps failing the start.
      A throw from the re-prepare is added as suppressed, and a `false` is logged.
      **Not changed.** Swapping the audio source from `NoAudioSource` to a real one on a prepared
      stream does not prepare the audio encoder. The app chooses the source when it builds the engine and
      does not call `changeAudioSource` (checked in its tree, 2026-12-01).
      **Tests.** `StreamBaseAudioOffStartTest` (eight tests): real `BaseEncoder` objects (spied), with only the
      prepare calls and the subclass `start(boolean)` stood in. On the unfixed branch the start with
      audio off, the second start after a stop, and the recording start threw
      `AudioEncoder not prepared yet`, and the failed-start test found the video encoder unprepared.
      The audio-on controls passed before and after. `./gradlew :library:testDebugUnitTest` passed.
      Not bench-verified: the consumer's issue lists the PDT checks.
      Marker: `git grep -n "GPX R74"`.

- [x] R75 — the two R72 leftovers (gpxstream-app #1171; fork edit covered by Andy's approval of fork
      edits through 2026-12-03)
      **The log line.** `First keyframe after holding N video frames (M ms)` read M from the limit's
      measurement, which restarts when the sender could not send video, so it could show 0 ms, or too
      short a time, after such frames although N frames were held. M is now the span from the first video frame held since
      `start()` to the keyframe, in its own field that the limit never reads. The limit is unchanged.
      **The frame after the clear.** Now forced by a test. `sendMediaFrame` returns at once while `running`
      is false, so a frame can reach the queue after the clear only if it passed the `running` check earlier
      and then waited for `holdLock`. The test parks `start()` inside its lock section (a hook in
      `sendsVideo()`, which `armHold()` calls under the lock), sets `running` as such a frame saw it, starts
      the frame thread, waits until it is blocked on the lock, and lets `start()` go on: the frame takes the
      lock after the clear, meets the armed hold and is held, and the old run's keyframe is gone. Its limit:
      it fixes the order by parking `start()`, so it would not catch a change that arms the hold in a
      second lock section after the clear.
      **Tests.** `BaseSenderTest`: `the first keyframe line reports the held time after frames the sender
      could not send` (failed on the previous code: 1000 ms where 2000 ms was held) and `a frame that
      reaches the lock after start clears meets the armed hold` (passes on the previous code too: it covers
      a window no test forced before). M is clamped at 0, so a keyframe stamped behind the first held frame
      reads 0 ms. The unit tests of common, encoder, library, rtmp, srt, whip, rtsp and udp passed. Not
      bench-verified.
      Marker: `grep -rn "GPX R75"`.

- [x] R76 — a microphone record is released when its stop throws (gpxstream-app #1167; fork edit covered by
      Andy's approval of fork edits through 2026-12-03)
      **Why.** `MicrophoneManager.stop()` called `audioRecord.stop()` and `release()` in a row. A throw from
      the stop skipped the release, the internal-audio record and both post-process effects, and the next
      `createMicrophone` replaced the field, so the record was never released.
      **What changed.** `stop()` releases each record in a `finally` and drops its field, and a throw from the
      microphone record still stops and releases the internal record and the effects. The throw still
      reaches the caller. If both records' stops throw (mix mode), the caller gets the internal record's.
      `MicrophoneManagerManual` inherits this.
      **Tests.** `MicrophoneStopReleaseTest`: 4 tests with a test subclass of `AudioRecord`; the 3 with a
      throwing stop fail without the change. The release of the post-process effects is not covered by a
      test. `gradlew clean assembleDebug test --continue` on the Mac passed: 567 tests, 0 failures,
      0 skipped. Not bench-verified; no way to make the platform's stop throw on the PDT is known.
      Marker: `git grep -n "GPX R76"`.

- [x] R77 — a stop reports disconnected without waiting for the WHIP DELETE (gpxstream-app #1230; fork edit
      covered by Andy's ruling of 2026-12-06 to ship it)
      **Why.** `WhipClient.teardown()` sent the DELETE inside `withTimeoutOrNull(100.milliseconds)`, but
      `writeDelete()` is a blocking `HttpURLConnection` call (5 s connect and read timeouts) that a coroutine
      timeout cannot interrupt. `onDisconnect()` fired only after it returned, so a slow or unreachable server
      delayed the disconnect report by up to the connection timeouts.
      **What changed.** `CommandsManager.prepareDelete()` captures the request state and returns the call;
      `writeDelete()` runs it. `teardown()` closes the DTLS connection and sender, then starts the DELETE on
      `Dispatchers.IO` and reports `onDisconnect()` at once, on a user stop and on a retry teardown alike.
      A DELETE error is logged as before. `onDisconnect()` no longer means the server session is gone: a
      connect started from it can reach the server while the old DELETE is in flight. Not checked: whether
      Millicast gives a second publish the same session address (it would need a stop and an immediate
      restart on the bench). A read-only review of 2026-12-06 was positive.
      **Tests.** `WhipConnectStopRaceTest`: a stop reports disconnected within 1 s while a 3 s DELETE is
      still in flight, and the DELETE still arrives at the session path. It fails on the old code. The
      `:whip` unit tests pass. A 10-stop check on the bench PDT (Ethernet, Millicast) timed the DELETE at
      80 to 115 ms and did not reproduce the slow close, so this fixes a cause that is plausible but not
      reproduced.
      Marker: `git grep -n "GPX R77"`.

- [x] R78 — a recording drops sound stamped before the file's first frame (gpxstream-app #1357; fork edit
      approved by Andy on 2026-12-07)
      **Why.** `AsyncBaseRecordController` counts each file from the first frame of either kind and clamped
      anything earlier to zero. The audio encoder delivers later than the video one, so a file that opened
      on video got 9 to 14 older Opus frames stacked at its first instant (measured on the app's files),
      which a player that plays sound end to end hears as that much delay.
      **What changed.** `sendFrame` drops an audio frame stamped before the file's start. Video keeps the
      clamp, so no keyframe is lost. The base class is shared by the AAC, FLV, MP4, WebM and MPEG-TS
      controllers.
      **Limit.** In a sound-only recording a video frame that arrives first still sets the file start, so sound
      stamped before it is dropped. gpxstream-app does not record sound alone.
      **Tests.** `AsyncBaseRecordControllerTest`: the two drop cases fail on the old code; the
      earlier-stamped video case passes on both. `gradlew clean assembleDebug test --continue` on the Mac
      passed: 571 tests, 0 failures, 0 skipped. Not bench-verified.
      Marker: `git grep -n "GPX R78"`.

- [x] R79 — a UDP close does not wait for a blocked read (gpxstream-app #1358; fork edit approved by Andy
      on 2026-12-07)
      **Why.** `UdpStreamSocketJava.close` called `disconnect()` before `close()`. On Android `disconnect()`
      takes the monitor a blocked `receive()` holds, so an SRT stop could wait for the server's next
      packet (about 1.1 s on the bench). Measured on the bench PDT (Android 15) with a plain
      `DatagramSocket` probe, 3 runs: `disconnect()` then `close()` with a blocked read took 2507 ms,
      `close()` alone 0 ms.
      **What changed.** The `disconnect()` call is removed. `close()` ends the blocked read.
      **Tests.** `UdpStreamSocketJavaCloseTest` models Android's locking, because a desktop JVM does not
      share it; it fails on the old code. Not bench-verified.
      Marker: `git grep -n "GPX R79"`.

- [x] R80 — the encoder restart limit counts from the first fault of its window (gpxstream-app #1026;
      ruled by Andy on 2026-12-10)
      **Why.** `canReset` measured the 30 s from the previous fault, so faults 29 s apart added up, and
      the fourth stopped the encoder although each earlier one had recovered. Found by the app's
      pre-beta audit by reading the code; not seen on a device.
      **What changed.** A window opens at a fault and lasts `RESET_ATTEMPTS_WINDOW_MS`. It holds
      `MAX_RESET_ATTEMPTS` restarts. A fault past its end opens a new window with a count of one. Both
      numbers are unchanged. It applies with a recovery owner (R69) and without one.
      **Limit.** An encoder that faults at a steady spacing of more than 10 s is restarted for as long
      as it keeps faulting.
      **Tests.** `StreamBaseEncoderRecoveryTest`: "faults 29 seconds apart keep being restarted" and "a
      fault after the window opens a new one with a count of one" fail on the old code. "the fourth fault
      within 30 seconds of the first is a give-up" passes on both. "the first fault opens the window even
      when the clock reads under 30 seconds" fails without the `resetAttempts == 0` check. `gradlew clean assembleDebug test
      --continue` on the Mac passed before that last test was added: 582 debug unit tests, 0 failures, 0 skipped. The `:library`
      tests passed with it. **Bench, 2026-12-10, on the PDT** at the app pin `df0cea929` (WHIP, HDMI input,
      recording on, forced stream-encoder crash): 4 crashes about 12 s apart were each restarted; 4 crashes about
      3 s apart ended in a give-up on the fourth, and the app rebuilt the encoder. Not run: a record-encoder crash,
      SRT and RTMP, a real codec crash, the picture at a receiver. The record is change 39 in gpxstream-app's
      `docs/runbooks/rootencoder-fork.md`.
      Marker: `git grep -n "GPX R80"`.

- [x] R81 — a connect answer says which connect it is for (gpxstream-app #1026; fork changes need no
      yes from Andy until he says otherwise, his standing grant of 2026-12-14)
      **Why.** The app stamps each connect answer with the ask of its last `startPublish`. A callback a
      client posted for an earlier connect, before a stop, and delivered after the next start on the same
      client carried the new ask, so the app could take it for the new connect's answer. Found by the
      app's pre-beta audit by reading; not seen on a device.
      **What changed.** `CallbackTag` (common) is a thread-local tag with `withTag`, `current` and a
      coroutine context `element`; `ConnectTag` is the one for connects. The RTMP, SRT and WHIP clients
      read the caller's tag in `connect()`, keep it with a connect deferred behind a stop (`ConnectGate.defer`
      and `endStop` carry it), and launch the connect job with the tag's element, so every callback the
      job and its children make reads that tag on whatever thread it runs. `BaseSender.start` launches the
      send loop with the tag it was started under, so "Error send packet" carries it too. A retry keeps the
      tag of the connect it retries. `onDisconnect` is not tagged by R81 (R86 tags it with the stop's
      caller); neither are `onNewBitrate` and
      `onStreamingStats`, which `BitrateManager` and `StreamingStatsMonitor` post to the main looper
      (measurements, not answers). RTSP and UDP carry no tag.
      **Tests.** `ConnectTagTest` (common): the tag's scope, a throw, the element across threads, the
      gate's deferred tag, and the send loop's failure. `SrtConnectTagTest`: a tagged connect's answers, an
      answer held past the next connect's start keeping its own tag, a deferred connect's tag, and a retry
      keeping its connect's tag. Not bench-verified.
      Marker: `git grep -n "GPX R81"`.

- [x] R82 — a camera report says which open it is for, and a refused or overtaken open does not mark the
      camera running (gpxstream-app #1026, audit causes C9 and C53; Andy's standing grant of 2026-12-14)
      **Why.** `openCameraId` set `isRunning` after its wait however the wait ended: an error, a disconnect
      or an open a close had overtaken all left it true with no camera open. `StreamBase` skips starting the
      video source while that flag is true, so a stop that landed inside an open could leave the next start
      with no camera picture. Separately, the app stamps each camera report with the ask of its last open,
      so a report for an earlier open delivered after the next one began carried the new ask. Found by the
      app's pre-beta audit by reading; not seen on a device.
      **What changed.** `CameraOpenTag` (a `CallbackTag`, R81) is read on the calling thread in
      `openCameraId` and set around every `CameraCallbacks` call that open causes, the capture session's
      callbacks and a reopen they start included. `isRunning` is set only when this open's own `onOpened`
      resolved the wait and the open is still current, checked and set under `runningLock`, the lock
      `closeCamera` moves the generation under; it is set before the characteristics read, which can throw
      after a real open. With no camera open, nothing after the wait runs (no `onCameraChanged`).
      `onOpened`'s generation check and its device assignment are one step under the same lock, and
      `closeCamera` takes the device to close under it, so a close cannot land between them and leave a
      device assigned that nothing closes. `isRunning` is volatile.
      **Limit.** An open whose capture session fails at once still reports "opened" after the failure (the
      audit's order 1 in `pass2-seam-camera-fork-2`); both reports carry the same tag.
      **Tests.** `Camera2ApiManagerOpenTest` (`:encoder` gains mockito-kotlin for tests): a good open, an
      error, a disconnect, an open a close overtook, and a report held past the next open's start. All five
      fail on the code before R82. Not bench-verified.
      Marker: `git grep -n "GPX R82"`.

- [x] R83 — a released stream refuses every start, and a stop on it does not prepare its encoders again
      (gpxstream-app #1026, audit causes C50 and C52; Andy's standing grant of 2026-12-14)
      **Why.** `StreamBase` kept no released flag. gpxstream-app reads its engine on one thread and starts a
      recording on another; when a rebuild released the engine in between, `startRecord` opened a file,
      started the graphics, the microphone and the video source the app shares between engines, failed on
      the released encoders ("not prepared yet"), and its cleanup stopped that shared video source under
      the engine that replaced this one. A stop on a released engine prepared its encoders again, which
      allocates codecs nothing will use. Found by the app's pre-beta audit by reading.
      **What changed.** `release()` sets `released` first, under `videoSourceStartLock`. `startStream`,
      `startRecord` (before the controller opens a file), `startPreview` and `warmSources` throw
      `StreamReleasedException` (an `IllegalStateException`) while it is set. `startSources` checks it again
      under `lifecycleLock` and `startVideoSourceIfNeeded` under `videoSourceStartLock`, so a release that
      begins after a start's own check still starts nothing; a preview or warm start refused there stops
      the graphics it started unless a stream or recording holds them. `release()`'s final block stops the
      video source and the graphics whatever `isOnPreview` says. The `autoHandle` surface callback starts
      no preview on a released instance. `stopStream` and `stopRecord` still stop the transport and the
      recording, then skip `stopSources`/`prepareEncoders` and return false. `prepareVideo` clears the flag
      once its own checks pass: preparing again is how a caller reuses an instance.
      **Limit.** A start a release overtook undoes what it did but not all of it: a stream start's
      transport was connected and stopped (one more `onDisconnect`), and a file a record start's controller
      opened can remain. The encoder resets and the scoped re-prepares are not refused; gpxstream-app never
      calls them on a released engine. A preview start that wins the camera-start lock just before a release still
      attaches its preview surface to graphics the release is stopping: a small leak on a dead instance.
      **Tests.** `StreamBaseReleasedTest`: five of the first six fail on the code before R83 (the sixth pins
      the ordinary stop's re-prepare); a seventh shows a preview start a release overtook stops its graphics.
      `StreamBaseAudioOffStartTest` still passes. Not bench-verified.
      Marker: `git grep -n "GPX R83"`.

- [x] R84 — the SRT handshake schedule has one copy (gpxstream-app #1026, audit leftover of C343; no
      behaviour change)
      **Why.** `firstCappedKnockMs` (R48's budget floor) walked its own copy of R8's doubling, and
      `pollHandshake` sent by another. A change to one would leave the floor short of the knock it exists
      to reach, with no test failing.
      **What changed.** `nextKnockGapMs` in `HandshakeTimeout.kt` is the schedule; both use it. The
      numbers are unchanged (knocks at 0, 250, 750, 1750 and 3750 ms; floor 4000 ms).
      **Knowingly untouched.** The two phases still share one deadline (R48's note); whether the
      conclusion phase needs its own quiet gap is a question for the consumer (gpxstream-app #1026).
      **Tests.** `HandshakeTimeoutTest` gains the gap sequence; the existing cases pass. Not bench-verified
      (nothing to bench: no behaviour change).
      Marker: `git grep -n "GPX R84"`.

- [x] R85 — test seams for the teardown lock, the SRT read loop and retry launches (gpxstream-app #1026,
      audit leftovers of C364 and the retry-during-stop test; no behaviour change)
      **Why.** Four tests proved a negative by sleeping: "two disconnects do not interleave" (500 ms, in
      the RTMP, SRT and WHIP race tests) and the SRT silent-server test (2.5 s). On a loaded machine a late
      event passes them. "a retry that arrives during a stop does not start" could not see the
      `gate.stopping()` guard in `reConnect`, because the stop had already cancelled the retry scope.
      **What changed.** Each of the three clients has `internal var teardownTrace`, told `WAITING` as a
      teardown asks for `teardownLock` and `ACQUIRED` once it holds it (`TeardownTrace`, common), and
      `internal val retryLaunches`, counting the retry jobs `reConnect` started. `SrtClient` has `internal
      var serverPacketTick`, called at the top of each pass of the connected read loop. Nothing in the
      library reads them.
      **Tests.** The interleave tests assert the order of the trace (the second teardown asks, the first
      is let go, then the second acquires). The silent-server test waits for three passes of the read
      loop on the moved clock. The retry tests assert no retry job was started. RTMP (77) and SRT (114)
      tests pass on the Mac. WHIP (50) passes too, run with `--no-daemon` outside Claude Code's Bash
      sandbox; a first report that it failed 16 of 17 came from a Gradle daemon started inside that
      sandbox, which kept the test JVM from reaching the fake ingest's LAN address. The WHIP interleave
      test fails with `teardownLock` removed.
      Marker: `git grep -n "GPX R85"`.

- [x] R86 — a stop's `onDisconnect` carries the tag of the call that stopped it (gpxstream-app #1026, audit
      cause C48 part 2; Andy's standing grant of 2026-12-14)
      **Why.** R81 tags connect answers but not `onDisconnect`, so gpxstream-app could name a close only by
      the order of the stops it issued. A stop forgotten at its 10 s limit, a failed start's own cleanup and
      an out-of-order close across a transport swap could take the wrong stop's name.
      **What changed.** In the RTMP, SRT and WHIP clients `disconnect()` reads `ConnectTag.current()` on the
      calling thread and launches its teardown with that tag's element, so the `onDisconnect` the teardown
      makes (through `withContext` and `onMainThread`) carries it. A stop made inside a connect's tag (a
      failed start stopping its transport) carries the connect's tag. A retry's own teardown raises no
      `onDisconnect`. A connect held behind the stop and started from its teardown launches with its own
      tag, so its callbacks carry the connect's tag.
      **Tests.** `SrtConnectTagTest`: a stop's close carries the stop's tag and an untagged stop's carries
      none; a connect deferred behind a tagged stop answers with its own tag while the stop's close carries
      the stop's. Both fail without R86. common 135, srt 117, rtmp 77, whip 50 pass (`--no-daemon`, outside
      the sandbox). The tests run Main as `UnconfinedTestDispatcher`, so the tag's survival across the real
      hop to the main thread rests on the coroutine library's rules, not on a run. Not bench-verified. Note for
      the consumer: `GenericTransport.disconnect()` (RTMP, SRT) does nothing once its transport state was
      reset (after a failed start, on a second stop), so such a stop raises no `onDisconnect`; the app only
      calls `stopStream` on a streaming engine.
      Marker: `git grep -n "GPX R86"`.

- [x] R87 — a throw on the video codec's callback thread does not end the process (gpxstream-app #1026, audit
      cause C4; Andy's standing grant of 2026-12-14)
      **Why.** The format callback had no catch and the two buffer callbacks caught `IllegalStateException`,
      so any other throw ended the app. Two throws were read on that thread: `sendSPSandPPS` on an H265
      `csd-0` it cannot parse, and the SRT and UDP senders on an incomplete parameter set. `WhipSender` threw
      the same way, from the WHIP connect coroutine.
      **What changed.** `BaseEncoder`'s input, output and format callbacks catch `RuntimeException` and give it
      to the codec-crash recovery (R69). `sendSPSandPPS` returns false for an H265 list that is not three sets,
      so `checkBuffer` extracts them from a frame. `SrtSender`, `UdpSender` and `WhipSender` drop an
      incomplete set as `RtmpSender` does (R13).
      **Tests.** `StreamBaseEncoderRecoveryTest`, `VideoEncoderCsdTest` and a `*SenderVideoInfoTest` in srt,
      udp and whip. Not bench-verified; no input that makes a codec do this is known.
      Marker: `git grep -n "GPX R87"`.

- [x] R91 — the server's video loss report is readable (gpxstream-app #1220, automatic bitrate).
      **Why.** Over WHIP the send queue does not see a limit beyond the device, so the app's bitrate
      control needs the loss Dolby reports. The reports were already decrypted for R90 and not read.
      **What.** `RtcpNackReader` keeps the newest receiver (or sender) report block for the video
      SSRC: fraction lost, arrival time and a count. The first block
      counts, and after it a block counts when its extended highest sequence number advanced, or fell
      by more than 3,000 (a receiver that started its count again, RFC 3550 A.1). A stalled link so
      ages instead of reading 0%. Whether Dolby restarts its count is not known. `getVideoLoss()` on the
      stream clients returns a `VideoLossReading` (`common`), null outside WHIP, before the first
      report and when not streaming. One reader serves one connection, so nothing carries over.
      **Limits.** The loss is what is left after resends. A caller that samples sees the newest report
      only. SRT's loss feedback is not read.
      **Tests.** `VideoLossTest`. Not bench-verified.
      Marker: `git grep -n "GPX R91"`.

- [x] R92 — the three clients do not drift unseen (gpxstream-app #1026, guard G-I). Test code and test
      build wiring only; the published library is the same.
      **What.** `ClientDriftTest` (`common`) fails when `connect(url, isRetry)`, the public `disconnect()`,
      `reConnect(delay, backupUrl)` or `connectFailed(gen)` differs between the three clients. The connect and stop race tests the three
      `ConnectStopRaceTest` files shared are one class, `ConnectStopRaceContract`, in `test-shared/`, which the
      three modules add to their test sources. `InboundSilenceContract` states what `getInboundSilenceMs()`
      answers for SRT and WHIP (RTMP has none). During a retry's backoff WHIP answers -1 and SRT still answers a
      number from the old session.
      **Tests.** Race and silence tests per client, before and after: RTMP 16 and 16, SRT 16 and 21, WHIP 19 and 24.
      Markers: `git grep -n "GPX R92"`.

- [x] R93 — the camera's surface swap and session store are under `runningLock` (gpxstream-app #1026).
      **What.** `Camera2ApiManager.prepareCamera` releases and stores the surface, and the session's
      `onConfigured` checks the open generation and stores the session, under the lock a close takes. A session
      configured after a close is closed and never started.
      **Tests.** `Camera2ApiManagerOpenTest`. Not bench-verified.
      Marker: `git grep -n "GPX R93"`.

- [x] R94 — an open refused as busy says so when `openCamera` throws (gpxstream-app #1026).
      **What.** `Camera2ApiManager` reported every thrown open as "Open camera <id> failed". A thrown
      `CameraAccessException` with reason `CAMERA_IN_USE` or `MAX_CAMERAS_IN_USE` now reads as the device
      callback's text, "Open camera failed: 1" or "2", so the app can tell a camera another client holds
      from one that will not work.
      **Tests.** `CameraBusyCodeTest`. Not bench-verified.
      Marker: `git grep -n "GPX R94"`.

- [x] R95 — one inbound-silence reading for SRT and WHIP (gpxstream-app #1026, finding R6-2).
      **What.** `InboundSilenceTracker` moves from `whip` to `common`, and `SrtClient` uses it in place of its own
      field. SRT now clears the reading in its teardown as WHIP does, so a retry's backoff answers -1 and not the
      old session's silence. The app does not use the fork's retry.
      **Tests.** `InboundSilenceContract` now requires -1 through a backoff from both clients.
      Marker: `git grep -n "GPX R95"`.

- [x] R96 — one bounded wait on the graphics thread (gpxstream-app #1026, finding R6-6).
      **What.** `GlStreamInterface.awaitGl` replaces the three hand-written waits. The messages are unchanged.
      Marker: `git grep -n "GPX R96"`.

- [x] R97 — one place takes the camera out under the lock (gpxstream-app #1026, finding R6-7).
      **What.** `Camera2ApiManager.takeHeld` and `closeHeld` serve `openCameraId`, `reOpen`, `closeCamera` and
      `failOpen`. Each keeps its own generation move. No behaviour change.
      **Tests.** The existing `Camera2ApiManagerOpenTest`. Not bench-verified.
      Marker: `git grep -n "GPX R97"`.

- [x] R98 — one encoder prepared again in place is written once per rule (gpxstream-app #1026, finding R6-3).
      **What.** `StreamBase.reprepareInPlace` serves `applyVideoRecCodec`, `applyVideoStreamConfig` and
      `applyVideoRecConfig`; `replayInPlace` serves `resetVideoEncoder` and the fault recovery; the portrait size
      swap is `setGlStreamSize` and `setGlRecordSize`. The restart conditions stay with each caller. In the two
      record paths a throw while removing the surface or stopping now clears the record codec claim too.
      **Tests.** `StreamBaseReprepareTest` (the order of the surface, stop and restart, a refused prepare, and the
      record encoder's failed replay), `StreamBaseEncoderRecoveryTest` and `StreamBaseTimestampOriginTest`. The
      order test covers the stream side. The record side's surface order, size and codec claim, and
      `applyVideoRecCodec`, have no test of their own. Not bench-verified.
      Marker: `git grep -n "GPX R98"`.

## Correction to R14's scope

The original item list described R14 from the old branch's commit titles, which overstated
what survives. Three of those changes are not in the old branch's final tree at all:

- **HTTPS with Bearer auth and the `?auth=` token parameter** reached upstream independently.
  `whip/webrtc/CommandsManager.kt` on `origin/master` already sends
  `Authorization: Bearer $token`, identically to `gpx-master`. The old branch's own commit
  `5d3148119` is titled "WHIP minimal Millicast fix + pedro upstream auth", which is that
  handover.
- **`transport-cc` and MID RTP header extensions** appear in commit `84d19931c` but a grep for
  `extmap` or `transport-cc` across `gpx-master`'s `rtsp/`, `whip/` and `library/` trees returns
  nothing outside a code comment. A later commit removed them.
- **H264 `profile-level-id`, `msid` and port 9** (commit `74eb7c2e5`) are likewise absent from
  the old branch's final `CommandsManager.kt`.

What actually survives, and is therefore what was re-applied: the DTLS client role and
`DtlsClient.kt`, the ICE binding-check and nomination retransmits, the held ICE socket closed on
disconnect, `a=setup` parsing into `SdpInfo.setupRole`, `lastOrNull` in `SdpParser`, the
1200-byte packet cap, `a=msid-semantic: WMS` without the wildcard, and the offer-SDP log.

## Verification status

`gradlew assembleDebug test` passes across every module and the sample app. The branch has
since been device-proven in stages — the current state per tag lives in
`.claude/gpx-branch-policy.md`'s "Verification status" section, which is the one home for that
claim. The WHIP behaviour above was originally established by testing against Dolby and
Millicast; it was re-derived here and then re-proven on the bench at `2.8.0-gpx1` (2026-08-02).

File-coverage check: every file the old branch changed (excluding its session-recap HTML) is
also changed on this branch, and this branch changes no other files.

## Two plan revisions made while applying R1–R11

**The StreamBase items are one block, not six.** R4 (keyframes on start), R9 (continuous
timestamps), R15 (`warmSources`), R18 (per-encoder profile/level) and R19 (record codec) all
live inside `library/src/main/java/com/pedro/library/base/StreamBase.kt` and reference each
other's fields. The old branch also carried three further StreamBase changes that were not on
the original item list: a `sourcesRunning` flag that makes `startSources`/`stopSources`
idempotent and transactional, an `isOnPreview` ordering fix in `startPreview`, and a
stream-encoder `MediaFormat` listener (`setStreamVideoFormatListener` /
`getLastStreamVideoFormat`). These are applied as one grouped set of commits against that file
rather than as separate re-applies.

**Comments are compressed as they are re-applied.** The old branch's StreamBase carries roughly
200 lines of doc comment that narrate the fork's own history — "Until gpxnative-ai#282 there
was...", "previously both startStream's catch...", "Moved AFTER the reset" — and cite session
and issue numbers that cannot be looked up from this repository. The durable facts inside them
are kept: that `MediaCodecInfo.CodecProfileLevel` constants are codec-namespaced so one pair
cannot serve two codecs, why each field is `@Volatile`, why the muxer label is advanced only
after the prepare that realises it, and why a replay may clear but never set the
prepared-codec claim. The narration around those facts is dropped.

## Old commits deliberately not re-applied

| Old commits | Reason |
|---|---|
| `891740643` + `b0c0332eb` | TextStreamObject log fix, then its revert. Net zero. |
| `20e3856cb` + `6be0e4f19` | WHIP in-band SPS level attempt, then its revert. Net zero. |
| `c125f4d1b` + `2d1855a90` | Added `?token=` then removed it. Collapses into R14 as `?auth=` only. |
| `f8f74f373` | Fixes bugs the legacy bundle introduced. Folded into R1/R5 rather than re-applied. |
| `668ccc4f0`, `25ac918b3`, `72bd535bf` | Session-recap HTML files; not code. |
| `b5426a617`, `cd1d3d5f3`, `1c9897787`, `8a837948e`, `b7d21328a` | Merge commits. |
| `2fefe4c0e` as one unit | The legacy bundle is decomposed into R1–R6. |

## Upstream changes that force a re-derivation rather than a textual re-apply

**`BaseEncoder.type` is now `com.pedro.common.Codec` (public field), not a `String` MIME.**
`getType()` and `setType()` were deleted. This affects R9, R17, R18 and R19.

**R19 redesign.** The old commits `021290036`, `c7a109a5c`, `3a5d075ed` and `0802b1120`
exist to mutate the record encoder's MIME string coherently on an already-prepared
encoder, and to stay exception-safe across that mutation. With an enum field the
assignment cannot throw partway, so the exception-safety wrapper is dropped. What is kept:
the ordering requirement that the record codec is applied *before* the muxer is prepared
(required by `docs/spec/recording-vod.md` MB-VOD-13 in gpxstream-app), the `volatile`
`prepared` flag, and the single source-lifecycle flag from `0802b1120`.

**R14 WHIP.** Upstream's `refactor-sdp` work moved parsers to `com.pedro.common`, changed
`SdpBody.createG711Body` / `createOpusBody` / `createAV1Body` signatures, deleted the
`spsString` / `ppsString` / `vpsString` accessors on `whip/webrtc/CommandsManager.kt`, and
added VP8/VP9 branches. None of the GPX WHIP work reached upstream — upstream still emits
`a=setup:actpass` and no `extmap` lines. The GPX behaviour to reproduce: HTTPS + Bearer
auth, `?auth=` token parameter, ICE retransmit, `a=setup:passive` with the DTLS client role
handshaker, socket teardown on failure, H264 `profile-level-id`, `msid`, port 9,
`transport-cc` and MID RTP header extensions, and the 1200-byte packet cap.

**R6 FLV.** Upstream changed `FlvMuxerRecordController.kt` in 8 commits (record-controller
codec checks, FLV fallback in `Camera1Base`, VP8/VP9 FLV packets). The AVCC SPS/PPS
fallback is re-derived against the new file, not patched in textually.

**R12 recording.** Upstream changed `Mpeg2TsMuxerRecordController.kt` (4 commits) and
`AsyncBaseRecordController.kt` (1 commit).

**R13 RtmpSender.** Upstream replaced the `else ->` branch with an explicit
`VideoCodec.H264 ->` branch and added VP8/VP9 and HE-AAC branches. The parameter-set guard
is re-placed inside the new branch structure.

## Verification

Build only (`gradlew assembleDebug`) plus the upstream unit tests. There is no device
verification available in this repository, and the WHIP/Millicast behaviour in R14 was
originally established by live testing against Dolby/Millicast ingest — that behaviour is
re-derived here but not re-proven.
