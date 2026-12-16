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

package com.pedro.encoder;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;

import com.pedro.common.AudioCodec;
import com.pedro.common.Codec;
import com.pedro.common.TimeUtils;
import com.pedro.encoder.audio.G711Codec;
import com.pedro.encoder.utils.CodecUtil;

import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Created by pedro on 18/09/19.
 */
public abstract class BaseEncoder implements EncoderCallback {

  private static final int MAX_RESET_ATTEMPTS = 3;
  private static final long RESET_ATTEMPTS_WINDOW_MS = 30_000;

  protected String TAG = "BaseEncoder";
  protected final G711Codec g711Codec = new G711Codec();
  private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
  private HandlerThread handlerThread;
  private volatile ExecutorService executorService;
  protected BlockingQueue<Frame> queue = new ArrayBlockingQueue<>(80);
  protected volatile MediaCodec codec;
  protected volatile long presentTimeUs;
  protected volatile boolean running = false;
  // GPX R10 — whether codec.start() has run since the last stop. Gates the flush on the stop path.
  private volatile boolean codecStarted = false;
  protected boolean isBufferMode = true;
  // GPX R9 — when true the timestamp baseline survives a stop/start cycle, so output PTS stays
  // across a restart instead of rebasing to zero. See forceContinuousTs(). Subclasses keep their
  // own rebase reference (firstTimestamp / tsBuffer).
  protected volatile boolean forceContinuousTs = false;
  protected CodecUtil.CodecType codecType = CodecUtil.CodecType.FIRST_COMPATIBLE_FOUND;
  private MediaCodec.Callback callback;
  private volatile long oldTimeStamp = 0L;
  protected boolean shouldReset = true;
  // GPX R80 — when the first fault of the current window happened. Read while resetAttempts > 0.
  private long resetWindowStartMs = 0;
  private int resetAttempts = 0;
  // GPX R69 — see setRecoveryOwner. runCount counts stops. pendingFault is the fault whose recovery
  // has not ended, guarded by faultLock.
  private volatile EncoderRecoveryOwner recoveryOwner;
  private final AtomicLong runCount = new AtomicLong();
  private final Object faultLock = new Object();
  private EncoderFault pendingFault;
  // GPX R19 — volatile because isPrepared() is read from app threads while this is written by a
  // reset(), on the recovery owner's thread (R69) or, with no owner, on the codec-callback thread. A
  // stale true reading there would wave through a caller that concluded nothing needs re-preparing.
  protected volatile boolean prepared = false;
  private Handler handler;
  private CodecErrorCallback encoderErrorCallback;
  public Codec type;
  protected CodecUtil.CodecTypeError typeError;
  protected TimestampMode timestampMode = TimestampMode.CLOCK;

  /**
   * GPX R69 — hand this encoder's faults to {@code owner} instead of restarting or stopping on the
   * codec thread. Null, the default, keeps upstream's handling. Set it before the first start.
   */
  public void setRecoveryOwner(EncoderRecoveryOwner owner) {
    this.recoveryOwner = owner;
  }

  /**
   * GPX R69 — true while the encoder still holds the codec that raised {@code fault} and has not been
   * stopped since. A stop, a release or a re-prepare that got there first makes it false.
   */
  public boolean isCurrentFault(EncoderFault fault) {
    return fault.getRunCount() == runCount.get() && fault.getCodec() == codec;
  }

  /**
   * GPX R69 — whether {@code fault} may be answered with a restart. Spends one of the tries, so call
   * it once per recovery.
   */
  public boolean allowRestart(EncoderFault fault) {
    return fault.getRestartAllowed() && canReset();
  }

  /** GPX R69 — the recovery of {@code fault} is over, however it ended. */
  public void endRecovery(EncoderFault fault) {
    synchronized (faultLock) {
      if (pendingFault == fault) pendingFault = null;
    }
  }

  public void setEncoderErrorCallback(CodecErrorCallback encoderErrorCallback) {
    this.encoderErrorCallback = encoderErrorCallback;
  }

  public void setTimestampMode(TimestampMode timestampMode) {
    if (isRunning()) return;
    this.timestampMode = timestampMode;
  }

  public void restart() {
    start(false);
    initCodec();
  }

  public void start(long startTs) {
    if (!prepared) throw new IllegalStateException(TAG + " not prepared yet. You must call prepare method before start it");
    // GPX R9 — continuous mode keeps the existing baseline so PTS carries on across a restart.
    // Otherwise each start rebases to the supplied timestamp.
    if (!forceContinuousTs || presentTimeUs == 0) presentTimeUs = startTs;
    shouldReset = true;
    // GPX R80 — a count of zero makes the next fault open a window.
    resetAttempts = 0;
    start(true);
    initCodec();
  }

  public void start() {
    start(TimeUtils.getCurrentTimeMicro());
  }

  /**
   * GPX R9 — keep the timestamp baseline across stop/start cycles so output PTS stays monotonic
   * across a
   * restart, such as a reconnect, instead of rebasing to zero. An HLS packager downstream reads a
   * rebase as a backward timestamp jump and emits a discontinuity. Default false.
   */
  public void forceContinuousTs(boolean force) {
    this.forceContinuousTs = force;
  }

  protected void setCallback() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && type != AudioCodec.G711) {
      // GPX R17 — this method creates a HandlerThread per call. Callers on the prepare path run
      // stop() first, which quits and joins the previous thread. VideoEncoder's configure-retry
      // calls setCallback twice with no stop() in between, so retire any thread still held rather
      // than leaving one per attempt. Idempotent after stop(): quitting an already-quit
      // HandlerThread does nothing.
      releaseCallbackThread();
      handlerThread = new HandlerThread(TAG);
      handlerThread.start();
      handler = new Handler(handlerThread.getLooper());
      createAsyncCallback();
      codec.setCallback(callback, handler);
    }
  }

  /**
   * GPX R17 — quit and join whatever HandlerThread {@link #setCallback()} last created, if any.
   * Split out so a caller that must re-register the async callback without going through the full
   * {@link #stop()} path can still retire the old thread.
   */
  protected void releaseCallbackThread() {
    if (handlerThread == null) return;
    try {
      // quitSafely is API 18+. handlerThread can only be non-null when setCallback ran, which is
      // itself gated at API 23, but lint cannot prove that.
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2) {
        handlerThread.quitSafely();
      } else {
        handlerThread.quit();
      }
      // Never join this thread from itself. In async mode MediaCodec.Callback runs on handlerThread,
      // so with no recovery owner (R69) the codec-crash recovery path (onOutputBufferAvailable -> reloadCodec -> reset ->
      // prepareVideoEncoder -> setCallback) arrives here already executing on the thread being
      // joined; it cannot exit while blocked on itself, so the join would burn its full timeout on
      // every recovery. The looper is quit above, so the thread exits once the callback unwinds.
      if (Thread.currentThread() != handlerThread) handlerThread.join(500);
    } catch (Exception ignored) {
    } finally {
      handlerThread = null;
      handler = null;
      callback = null;
    }
  }

  private void initCodec() {
    running = true;
    if (type != AudioCodec.G711) {
      codec.start();
      codecStarted = true;
      // GPX R69 — see onCodecStarted.
      onCodecStarted();
    }
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || type == AudioCodec.G711) {
      executorService = Executors.newSingleThreadExecutor();
      executorService.submit(() -> {
        while (running) {
          try {
            getDataFromEncoder();
          } catch (IllegalStateException e) {
            Log.i(TAG, "Encoding error", e);
            // GPX R69 — the codec is read here, so the fault names the one that threw.
            MediaCodec faulted = codec;
            new Thread(() -> reloadCodec(faulted, e), TAG + " recovery").start();
            return;
          }
        }
      });
    }
  }

  /** GPX R69 — runs right after {@code codec.start()}, on the thread that started it. */
  protected void onCodecStarted() {
  }

  public abstract boolean reset();

  public abstract void start(boolean resetTs);

  protected abstract void stopImp();

  protected boolean checkValidTimeStamp(MediaCodec.BufferInfo info) {
    boolean valid = oldTimeStamp <= info.presentationTimeUs;
    oldTimeStamp = info.presentationTimeUs;
    return valid;
  }

  private void reloadCodec(MediaCodec faultedCodec, IllegalStateException e) {
    // GPX R69 — with an owner, a recoverable crash spends a try like any other.
    EncoderRecoveryOwner owner = recoveryOwner;
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
      if (e instanceof MediaCodec.CodecException) {
        if (((MediaCodec.CodecException) e).isTransient()) {
          return;
        }
        if (((MediaCodec.CodecException) e).isRecoverable()) {
          if (owner != null) handOff(owner, faultedCodec, e, false);
          else reset();
          return;
        }
      }
    }
    if (owner != null) {
      handOff(owner, faultedCodec, e, true);
      return;
    }
    //Sometimes encoder crash, we will try recover it. Reset encoder a time if crash
    CodecErrorCallback callback = encoderErrorCallback;
    if (callback != null) shouldReset = callback.onEncodeError(typeError, e);
    if (shouldReset && canReset()) {
      Log.e(TAG, typeError.name() + ". Encoder crashed, trying to recover it", e);
      reset();
    } else {
      Log.e(TAG, typeError.name() + ". Encoder crashed, stopping it", e);
      stop();
    }
  }

  /**
   * GPX R69 — give a fault to the owner, once per codec: more faults of the same codec while its
   * recovery is pending are dropped, so one bad codec cannot spend the tries in a burst. A fault of a
   * codec that has been replaced or is being stopped is dropped too.
   */
  private void handOff(EncoderRecoveryOwner owner, MediaCodec faultedCodec, IllegalStateException e,
      boolean askErrorCallback) {
    EncoderFault fault;
    synchronized (faultLock) {
      long run = runCount.get();
      if (!running || faultedCodec != codec) return;
      EncoderFault pending = pendingFault;
      if (pending != null && pending.getCodec() == faultedCodec && pending.getRunCount() == run) {
        return;
      }
      fault = new EncoderFault(faultedCodec, run, e);
      pendingFault = fault;
    }
    try {
      CodecErrorCallback callback = encoderErrorCallback;
      if (askErrorCallback && callback != null) {
        fault.setRestartAllowed(callback.onEncodeError(typeError, e));
      }
      Log.e(TAG, typeError.name() + ". Encoder crashed, handing it to its owner", e);
      owner.onEncoderFault(this, fault);
    } catch (Throwable t) {
      // Nothing may leave a codec callback. The mark is cleared so a later fault is not swallowed.
      Log.e(TAG, "Encoder fault hand-off failed", t);
      endRecovery(fault);
    }
  }

  private boolean canReset() {
    long now = TimeUtils.getCurrentTimeMillis();
    // GPX R80 — the window starts at its first fault and later faults do not move it. A fault past
    // its end opens a new window with a count of one.
    if (resetAttempts == 0 || now - resetWindowStartMs > RESET_ATTEMPTS_WINDOW_MS) {
      resetWindowStartMs = now;
      resetAttempts = 0;
    }
    resetAttempts++;
    return resetAttempts <= MAX_RESET_ATTEMPTS;
  }

  public void stop() {
    stop(true);
  }

  public void stop(boolean resetTs) {
    // GPX R9 — keep the timestamp baseline when forceContinuousTs is set.
    if (resetTs && !forceContinuousTs) {
      presentTimeUs = 0;
    }
    running = false;
    // GPX R69 — see isCurrentFault. After running is cleared, so handOff never pairs the new count
    // with a codec that is being stopped.
    runCount.incrementAndGet();
    stopImp();
    if (handlerThread != null) {
      if (handlerThread.getLooper() != null) {
        handlerThread.getLooper().getThread().interrupt();
        handlerThread.getLooper().quit();
      }
      handlerThread.quit();
      // GPX R10 — only flush a codec that reached Executing. Flushing one merely Configured --
      // prepared but never started, which is every cold-start re-prepare -- makes MediaCodec log
      // "flush() is valid only at Executing states" natively before throwing the
      // IllegalStateException swallowed here.
      if (codec != null && codecStarted) {
        try {
          codec.flush();
        } catch (IllegalStateException ignored) { }
      }
      codecStarted = false;
      //wait for thread to die for 500ms.
      try {
        handlerThread.getLooper().getThread().join(500);
      } catch (Exception ignored) { }
    }
    ExecutorService executor = executorService;
    if (executor != null) {
      executor.shutdownNow();
      try {
        executor.awaitTermination(500, TimeUnit.MILLISECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    queue.clear();
    queue = new ArrayBlockingQueue<>(80);
    try {
      codec.stop();
      codec.release();
      codec = null;
    } catch (IllegalStateException | NullPointerException e) {
      // GPX R69 — a crashed codec throws from stop(). Release it all the same, or it can hold the
      // hardware encoder its replacement needs.
      MediaCodec failed = codec;
      codec = null;
      if (failed != null) {
        try {
          failed.release();
        } catch (Exception ignored) { }
      }
    }
    prepared = false;
    oldTimeStamp = 0L;
  }

  protected abstract MediaCodecInfo chooseEncoder(String mime);

  protected void getDataFromEncoder() throws IllegalStateException {
    if (type == AudioCodec.G711) {
      processG711();
      return;
    }
    MediaCodec codec = this.codec;
    if (codec == null) return;
    if (isBufferMode) {
      int inBufferIndex = codec.dequeueInputBuffer(0);
      if (inBufferIndex >= 0) {
        inputAvailable(codec, inBufferIndex);
      }
    }
    while (running) {
      int outBufferIndex = codec.dequeueOutputBuffer(bufferInfo, 0);
      if (outBufferIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
        MediaFormat mediaFormat = codec.getOutputFormat();
        formatChanged(codec, mediaFormat);
      } else if (outBufferIndex >= 0) {
        outputAvailable(codec, outBufferIndex, bufferInfo);
      } else {
        break;
      }
    }
  }

  protected abstract Frame getInputFrame() throws InterruptedException;

  protected abstract long calculatePts(Frame frame, long presentTimeUs);

  private void processInput(@NonNull ByteBuffer byteBuffer, @NonNull MediaCodec mediaCodec,
      int inBufferIndex) throws IllegalStateException {
    try {
      Frame frame = getInputFrame();
      while (frame == null) frame = getInputFrame();
      byteBuffer.clear();
      int size = Math.max(0, Math.min(frame.getSize(), byteBuffer.remaining()));
      byteBuffer.put(frame.getBuffer(), frame.getOffset(), size);
      long pts = calculatePts(frame, presentTimeUs);
      mediaCodec.queueInputBuffer(inBufferIndex, 0, size, pts, 0);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (NullPointerException | IndexOutOfBoundsException e) {
      Log.i(TAG, "Encoding error", e);
    }
  }

  protected abstract boolean checkBuffer(@NonNull ByteBuffer byteBuffer,
      @NonNull MediaCodec.BufferInfo bufferInfo);

  protected abstract void sendBuffer(@NonNull ByteBuffer byteBuffer,
      @NonNull MediaCodec.BufferInfo bufferInfo);

  private void processOutput(@NonNull ByteBuffer byteBuffer, @NonNull MediaCodec mediaCodec,
      int outBufferIndex, @NonNull MediaCodec.BufferInfo bufferInfo) throws IllegalStateException {
    if (checkBuffer(byteBuffer, bufferInfo)) sendBuffer(byteBuffer, bufferInfo);
    mediaCodec.releaseOutputBuffer(outBufferIndex, false);
  }

  public void forceCodecType(CodecUtil.CodecType codecType) {
    this.codecType = codecType;
  }

  public boolean isRunning() {
    return running;
  }

  /**
   * GPX R19 — true when a codec has been configured successfully and not stopped since.
   *
   * Distinct from {@link #isRunning()}: an encoder can be prepared but not started, which is every
   * cold-start re-prepare, and {@link #stop()} clears this without the caller preparing again.
   *
   * A caller deciding whether a codec change is a no-op cannot read the stored type, profile and
   * level fields instead, because those are written before configure() and survive its failure, so
   * they describe what was requested rather than what exists.
   */
  public boolean isPrepared() {
    return prepared;
  }

  @Override
  public void inputAvailable(@NonNull MediaCodec mediaCodec, int inBufferIndex)
      throws IllegalStateException {
    ByteBuffer byteBuffer;
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
      byteBuffer = mediaCodec.getInputBuffer(inBufferIndex);
    } else {
      byteBuffer = mediaCodec.getInputBuffers()[inBufferIndex];
    }
    processInput(byteBuffer, mediaCodec, inBufferIndex);
  }

  @Override
  public void outputAvailable(@NonNull MediaCodec mediaCodec, int outBufferIndex,
      @NonNull MediaCodec.BufferInfo bufferInfo) throws IllegalStateException {
    ByteBuffer byteBuffer;
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
      byteBuffer = mediaCodec.getOutputBuffer(outBufferIndex);
    } else {
      byteBuffer = mediaCodec.getOutputBuffers()[outBufferIndex];
    }
    processOutput(byteBuffer, mediaCodec, outBufferIndex, bufferInfo);
  }

  @RequiresApi(api = Build.VERSION_CODES.M)
  private void createAsyncCallback() {
    callback = new MediaCodec.Callback() {
      @Override
      public void onInputBufferAvailable(@NonNull MediaCodec mediaCodec, int inBufferIndex) {
        try {
          inputAvailable(mediaCodec, inBufferIndex);
        } catch (RuntimeException e) {
          onCallbackThrew(mediaCodec, e);
        }
      }

      @Override
      public void onOutputBufferAvailable(@NonNull MediaCodec mediaCodec, int outBufferIndex,
          @NonNull MediaCodec.BufferInfo bufferInfo) {
        try {
          outputAvailable(mediaCodec, outBufferIndex, bufferInfo);
        } catch (RuntimeException e) {
          onCallbackThrew(mediaCodec, e);
        }
      }

      @Override
      public void onError(@NonNull MediaCodec mediaCodec, @NonNull MediaCodec.CodecException e) {
        Log.e(TAG, "Error", e);
        CodecErrorCallback callback = encoderErrorCallback;
        if (callback != null) callback.onCodecError(typeError, e);
        // GPX R69 — the codec's own error report goes into the owner's recovery. With no owner it is
        // only logged and passed on, as upstream.
        EncoderRecoveryOwner owner = recoveryOwner;
        if (owner != null && !e.isTransient()) handOff(owner, mediaCodec, e, false);
      }

      @Override
      public void onOutputFormatChanged(@NonNull MediaCodec mediaCodec,
          @NonNull MediaFormat mediaFormat) {
        try {
          formatChanged(mediaCodec, mediaFormat);
        } catch (RuntimeException e) {
          onCallbackThrew(mediaCodec, e);
        }
      }
    };
  }

  /**
   * GPX R87 — a throw that leaves a codec callback ends the process, so each one is caught here and
   * goes the way of a codec crash: a restart, or a stop when the tries are spent.
   */
  private void onCallbackThrew(MediaCodec faultedCodec, RuntimeException e) {
    Log.e(TAG, "Encoding error", e);
    reloadCodec(faultedCodec,
        e instanceof IllegalStateException ? (IllegalStateException) e : new IllegalStateException(e));
  }

  private void processG711() {
    try {
      Frame frame = getInputFrame();
      while (frame == null) frame = getInputFrame();
      byte[] data = g711Codec.encode(frame.getBuffer(), frame.getOffset(), frame.getSize());
      ByteBuffer buffer = ByteBuffer.wrap(data, 0, data.length);
      bufferInfo.presentationTimeUs = calculatePts(frame, presentTimeUs);
      bufferInfo.size = data.length;
      bufferInfo.offset = 0;
      sendBuffer(buffer, bufferInfo);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (NullPointerException | IndexOutOfBoundsException e) {
      Log.i(TAG, "Encoding error", e);
    }
  }
}
