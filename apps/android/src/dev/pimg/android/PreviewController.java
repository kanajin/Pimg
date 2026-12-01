package dev.pimg.android;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.graphics.drawable.AnimatedImageDrawable;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.Surface;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/** A read-only local viewer. Platform players are touched only on the media looper. */
final class PreviewController implements AutoCloseable {
  static final int IMAGE_LIMIT = 2048;

  record Snapshot(
      String phase,
      String message,
      int position,
      int duration,
      boolean playing,
      int width,
      int height) {}

  interface Listener {
    void source(String name, String mime, Uri uri);

    void image(Drawable drawable, String detail);

    void state(Snapshot snapshot);
  }

  private final Context context;
  private final Listener listener;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final HandlerThread thread = new HandlerThread("Pimg-preview-player");
  private final Handler worker;
  private final ExecutorService imageWorker =
      Executors.newSingleThreadExecutor(r -> new Thread(r, "Pimg-preview-reader"));
  private final AtomicLong generation = new AtomicLong();
  private volatile boolean closed;
  private volatile Snapshot snapshot = new Snapshot("idle", "", 0, 0, false, 0, 0);
  private AnimatedImageDrawable animation;
  private LoadTask loading;
  private Future<?> reading;
  // The following fields belong to the player looper.
  private MediaPlayer player;
  private Surface surface;
  private boolean prepared;
  private boolean video;
  private boolean wantedPlay;
  private int savedPosition;
  private int pendingSeek = -1;
  private boolean restoringEnd;
  private int videoWidth, videoHeight;
  private AudioFocusRequest focusRequest;
  private final AudioAttributes audio =
      new AudioAttributes.Builder()
          .setUsage(AudioAttributes.USAGE_MEDIA)
          .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
          .build();

  PreviewController(Context context, Listener listener) {
    this.context = context.getApplicationContext();
    this.listener = listener;
    thread.start();
    worker = new Handler(thread.getLooper());
  }

  Snapshot snapshot() {
    return snapshot;
  }

  private boolean current(long token) {
    return !closed && generation.get() == token;
  }

  private void emit(long token, Snapshot state) {
    if (!current(token)) return;
    snapshot = state;
    main.post(
        () -> {
          if (current(token)) listener.state(state);
        });
  }

  private void fail(long token, String text) {
    worker.post(
        () -> {
          if (!current(token)) return;
          releasePlayer();
          emit(token, new Snapshot("error", text, 0, 0, false, 0, 0));
        });
  }

  void load(String assetId, int position, boolean autoplay) {
    if (closed) return;
    long token = generation.incrementAndGet();
    cancelRead();
    worker.post(
        () -> {
          releasePlayer();
          savedPosition = Math.max(0, position);
          wantedPlay = autoplay;
          emit(token, new Snapshot("loading", "正在读取本地原件…", position, 0, false, 0, 0));
        });
    LoadTask task = new LoadTask();
    loading = task;
    reading =
        imageWorker.submit(
            () -> {
              try (Store store = new Store(context)) {
                JSONObject asset = store.asset(assetId);
                String name = asset.getString("name"), mime = asset.getString("mime");
                Uri fallback = Uri.parse(asset.getString("uri"));
                main.post(
                    () -> {
                      if (current(token)) listener.source(name, mime, fallback);
                    });
                task.signal.throwIfCanceled();
                Uri uri = new Media(context, store).playable(asset);
                main.post(
                    () -> {
                      if (current(token)) listener.source(name, mime, uri);
                    });
                if (mime.startsWith("image/")) decodeImage(task, uri, token);
                else if (mime.startsWith("audio/") || mime.startsWith("video/")) {
                  AssetFileDescriptor descriptor =
                      context.getContentResolver().openAssetFileDescriptor(uri, "r", task.signal);
                  if (descriptor == null) throw new IOException("无法读取媒体文件");
                  task.install(descriptor);
                  worker.post(
                      () -> {
                        try {
                          if (!current(token) || task.signal.isCanceled()) return;
                          preparePlayer(descriptor, mime.startsWith("video/"), token);
                        } catch (Exception error) {
                          releasePlayer();
                          emit(
                              token, new Snapshot("error", "此文件无法内置播放，请尝试系统打开", 0, 0, false, 0, 0));
                        } finally {
                          task.closeDescriptor();
                        }
                      });
                } else throw new IOException("此格式尚不支持内置查看，请使用系统打开");
              } catch (Exception error) {
                task.closeDescriptor();
                if (current(token) && !task.signal.isCanceled())
                  fail(
                      token,
                      error instanceof SecurityException
                          ? "媒体权限已撤销，请返回图库重新授权"
                          : error instanceof IOException
                              ? "文件缺失、权限不足或格式不支持；可返回重新授权，或尝试系统打开"
                              : "读取失败，请返回刷新或使用系统打开");
              }
            });
  }

  private void decodeImage(LoadTask task, Uri uri, long token) throws IOException {
    int[] original = new int[2];
    ImageDecoder.Source source =
        ImageDecoder.createSource(
            () -> {
              task.signal.throwIfCanceled();
              AssetFileDescriptor descriptor =
                  context.getContentResolver().openAssetFileDescriptor(uri, "r", task.signal);
              if (descriptor == null) throw new IOException("图片不可读取");
              task.install(descriptor);
              return descriptor;
            });
    Drawable drawable;
    try {
      drawable = ImageDecoder.decodeDrawable(source, (decoder, info, input) -> {
        task.signal.throwIfCanceled();
        original[0] = info.getSize().getWidth();
        original[1] = info.getSize().getHeight();
        double scale = Math.min(1.0, (double) IMAGE_LIMIT / Math.max(original[0], original[1]));
        decoder.setTargetSize(Math.max(1, (int) (original[0] * scale)),
            Math.max(1, (int) (original[1] * scale)));
        decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
        decoder.setOnPartialImageListener(error -> false);
      });
    } catch (OutOfMemoryError exhausted) {
      task.closeDescriptor();
      throw new IOException("图片解码资源不足", exhausted);
    } catch (Exception error) {
      task.closeDescriptor();
      throw error;
    }
    // AnimatedImageDrawable continues reading its source while playing.
    if (!(drawable instanceof AnimatedImageDrawable)) task.closeDescriptor();
    String detail = (drawable instanceof AnimatedImageDrawable ? "动态预览 " : "静态预览 ")
        + drawable.getIntrinsicWidth() + " × " + drawable.getIntrinsicHeight()
        + "；原图 " + original[0] + " × " + original[1] + "。最长2048px。";
    main.post(() -> {
      if (!current(token) || task.signal.isCanceled()) {
        disposeImage(drawable);
        task.closeDescriptor();
        return;
      }
      listener.image(drawable, detail);
      if (drawable instanceof AnimatedImageDrawable animated) {
        animation = animated;
        animated.start();
      }
      Snapshot state = new Snapshot("image", detail, 0, 0, animation != null,
          drawable.getIntrinsicWidth(), drawable.getIntrinsicHeight());
      snapshot = state;
      listener.state(state);
    });
  }

  static void disposeImage(Drawable drawable) {
    if (drawable instanceof AnimatedImageDrawable animated) {
      animated.stop();
      animated.clearAnimationCallbacks();
      animated.setCallback(null);
    } else if (drawable instanceof BitmapDrawable bitmap) {
      bitmap.getBitmap().recycle();
    }
  }

  private void preparePlayer(AssetFileDescriptor descriptor, boolean isVideo, long token)
      throws IOException {
    boolean autoplay = wantedPlay;
    releasePlayer();
    wantedPlay = autoplay;
    video = isVideo;
    prepared = false;
    videoWidth = videoHeight = 0;
    MediaPlayer next = new MediaPlayer();
    player = next;
    next.setAudioAttributes(audio);
    next.setDataSource(descriptor);
    if (video && surface != null && surface.isValid()) next.setSurface(surface);
    next.setOnPreparedListener(
        p -> {
          if (!current(token) || p != player) return;
          prepared = true;
          try {
            if (p.getDuration() > 0 && savedPosition >= p.getDuration()) {
              wantedPlay = false;
              beginSeek(token, Math.max(0, p.getDuration() - 1), true);
              return;
            }
            if (savedPosition > 0 || (video && !wantedPlay)) {
              beginSeek(token, savedPosition, false);
              return;
            }
            if (wantedPlay) startPlayer(token);
            publishPlayback(token, "ready", "点击播放 / 暂停；拖动进度可定位");
          } catch (IllegalStateException error) {
            fail(token, "播放器状态失效，请重新打开");
          }
        });
    next.setOnSeekCompleteListener(
        p -> {
          if (!current(token) || p != player || !prepared) return;
          try {
            pendingSeek = -1;
            if (restoringEnd) {
              wantedPlay = false;
              emit(
                  token,
                  new Snapshot(
                      "ended",
                      "播放结束",
                      p.getDuration(),
                      p.getDuration(),
                      false,
                      videoWidth,
                      videoHeight));
              return;
            }
            if (wantedPlay) startPlayer(token);
            publishPlayback(token, "ready", "已定位");
          } catch (IllegalStateException error) {
            fail(token, "定位失败，请重新打开");
          }
        });
    next.setOnVideoSizeChangedListener(
        (p, w, h) -> {
          if (current(token) && p == player) {
            videoWidth = w;
            videoHeight = h;
            if (prepared && pendingSeek < 0) publishPlayback(token, "ready", "");
          }
        });
    next.setOnCompletionListener(
        p -> {
          if (!current(token) || p != player) return;
          wantedPlay = false;
          abandonFocus();
          emit(
              token,
              new Snapshot(
                  "ended",
                  "播放结束",
                  p.getDuration(),
                  p.getDuration(),
                  false,
                  videoWidth,
                  videoHeight));
          worker.removeCallbacks(ticker);
        });
    next.setOnErrorListener(
        (p, what, extra) -> {
          if (current(token) && p == player) {
            releasePlayer();
            emit(token, new Snapshot("error", "系统解码器不支持此媒体或文件已不可读；可使用系统打开", 0, 0, false, 0, 0));
          }
          return true;
        });
    next.prepareAsync();
  }

  private void startPlayer(long token) {
    if (player == null || !prepared || pendingSeek >= 0 || !current(token)) return;
    if (video && (surface == null || !surface.isValid())) return;
    if (focusRequest == null) {
      focusRequest =
          new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
              .setAudioAttributes(audio)
              .setOnAudioFocusChangeListener(change -> focusChanged(token, change), worker)
              .build();
      if (context.getSystemService(AudioManager.class).requestAudioFocus(focusRequest)
          != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
        focusRequest = null;
        wantedPlay = false;
        publishPlayback(token, "ready", "暂时无法取得音频焦点，请重试播放");
        return;
      }
    }
    player.start();
    worker.removeCallbacks(ticker);
    worker.postDelayed(ticker, 250);
  }

  private void focusChanged(long token, int change) {
    if (!current(token)) return;
    if (change < 0) {
      wantedPlay = false;
      pauseInternal(token, "音频焦点已变化，已暂停");
    }
  }

  private final Runnable ticker =
      new Runnable() {
        @Override
        public void run() {
          long token = generation.get();
          if (player == null || !prepared || closed) return;
          try {
            publishPlayback(token, "ready", "");
            if (player.isPlaying()) worker.postDelayed(this, 250);
          } catch (IllegalStateException error) {
            fail(token, "播放器已停止，请重新打开");
          }
        }
      };

  private void publishPlayback(long token, String phase, String message) {
    if (player == null || !prepared) return;
    emit(
        token,
        new Snapshot(
            phase,
            message,
            player.getCurrentPosition(),
            player.getDuration(),
            player.isPlaying(),
            videoWidth,
            videoHeight));
  }

  void toggle() {
    long token = generation.get();
    worker.post(
        () -> {
          if (!current(token) || player == null || !prepared) return;
          try {
            if (player.isPlaying()) {
              wantedPlay = false;
              pauseInternal(token, "已暂停");
            } else {
              wantedPlay = true;
              if ("ended".equals(snapshot.phase())) {
                beginSeek(token, 0, false);
                return;
              } else startPlayer(token);
              publishPlayback(token, "ready", "");
            }
          } catch (IllegalStateException error) {
            fail(token, "播放器已停止，请重新打开");
          }
        });
  }

  void pause() {
    long token = generation.get();
    worker.post(
        () -> {
          wantedPlay = false;
          pauseInternal(token, "已暂停");
        });
  }

  private void pauseInternal(long token, String message) {
    if (!current(token) || player == null || !prepared) return;
    try {
      if (player.isPlaying()) player.pause();
      abandonFocus();
      worker.removeCallbacks(ticker);
      publishPlayback(token, "ready", message);
    } catch (IllegalStateException error) {
      fail(token, "播放器状态失效，请重新打开");
    }
  }

  void seek(int millis) {
    long token = generation.get();
    worker.post(
        () -> {
          if (!current(token) || player == null || !prepared) return;
          try {
            beginSeek(token, millis, false);
          } catch (IllegalStateException error) {
            fail(token, "当前文件无法定位，请尝试系统打开");
          }
        });
  }

  private void beginSeek(long token, int millis, boolean end) {
    pendingSeek = Math.max(0, Math.min(millis, Math.max(0, player.getDuration() - 1)));
    restoringEnd = end;
    worker.removeCallbacks(ticker);
    player.seekTo(pendingSeek, MediaPlayer.SEEK_CLOSEST);
    emit(
        token,
        new Snapshot(
            "loading",
            "正在恢复 / 定位画面…",
            pendingSeek,
            player.getDuration(),
            wantedPlay,
            videoWidth,
            videoHeight));
  }

  void surface(Surface value) {
    worker.post(
        () -> {
          if (value != null && !value.isValid()) {
            surface = null;
            if (player != null && video) fail(generation.get(), "视频画面已释放，请重新读取");
            return;
          }
          surface = value;
          if (player == null || !video) return;
          try {
            player.setSurface(value);
            if (value != null && value.isValid() && prepared && pendingSeek < 0) {
              if (wantedPlay) startPlayer(generation.get());
              else
                beginSeek(
                    generation.get(),
                    "ended".equals(snapshot.phase())
                        ? Math.max(0, player.getDuration() - 1)
                        : player.getCurrentPosition(),
                    "ended".equals(snapshot.phase()));
            } else if (value == null && prepared) pauseInternal(generation.get(), "画面已关闭，播放暂停");
          } catch (IllegalStateException | IllegalArgumentException error) {
            // Surface can be released between isValid() and the native setSurface call.
            surface = null;
            fail(generation.get(), "视频画面不可用，请重新打开");
          }
        });
  }

  void suspend() {
    generation.incrementAndGet();
    cancelRead();
    snapshot = new Snapshot("idle", "已释放查看资源", 0, 0, false, 0, 0);
    worker.post(
        () -> {
          releasePlayer();
          surface = null;
        });
  }

  private void cancelRead() {
    if (animation != null) {
      disposeImage(animation);
      animation = null;
    }
    if (loading != null) {
      loading.cancel();
      loading = null;
    }
    if (reading != null) {
      reading.cancel(true);
      reading = null;
    }
  }

  private void abandonFocus() {
    if (focusRequest != null) {
      context.getSystemService(AudioManager.class).abandonAudioFocusRequest(focusRequest);
      focusRequest = null;
    }
  }

  private void releasePlayer() {
    worker.removeCallbacks(ticker);
    prepared = false;
    wantedPlay = false;
    pendingSeek = -1;
    restoringEnd = false;
    if (player != null) {
      MediaPlayer old = player;
      player = null;
      old.setOnPreparedListener(null);
      old.setOnSeekCompleteListener(null);
      old.setOnCompletionListener(null);
      old.setOnErrorListener(null);
      old.setOnVideoSizeChangedListener(null);
      old.release();
    }
    abandonFocus();
  }

  @Override
  public void close() {
    if (closed) return;
    closed = true;
    generation.incrementAndGet();
    cancelRead();
    imageWorker.shutdownNow();
    worker.post(
        () -> {
          releasePlayer();
          surface = null;
          thread.quitSafely();
        });
  }

  private static final class LoadTask {
    final CancellationSignal signal = new CancellationSignal();
    final AtomicReference<AssetFileDescriptor> descriptor = new AtomicReference<>();

    void install(AssetFileDescriptor value) throws IOException {
      AssetFileDescriptor old = descriptor.getAndSet(value);
      if (old != null) old.close();
      if (signal.isCanceled()) {
        closeDescriptor();
        throw new android.os.OperationCanceledException();
      }
    }

    void closeDescriptor() {
      AssetFileDescriptor fd = descriptor.getAndSet(null);
      if (fd != null)
        try {
          fd.close();
        } catch (IOException ignored) {
        }
    }

    void cancel() {
      signal.cancel();
      closeDescriptor();
    }
  }
}
