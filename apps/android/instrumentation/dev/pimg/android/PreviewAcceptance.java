package dev.pimg.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.widget.ImageView;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import org.json.JSONObject;

/** Separate instrumentation APK; no acceptance hooks are exported by the user APK. */
public final class PreviewAcceptance extends Instrumentation {
  private Bundle arguments;
  private int checks;

  @Override
  public void onCreate(Bundle args) {
    arguments = args;
    start();
  }

  private void check(boolean value, String description) throws Exception {
    if (!value) throw new Exception(description);
    checks++;
    Bundle result = new Bundle();
    result.putString("stream", "PASS: " + description + "\n");
    sendStatus(0, result);
  }

  private Object field(Object object, String name) throws Exception {
    Field f = object.getClass().getDeclaredField(name);
    f.setAccessible(true);
    return f.get(object);
  }

  private PreviewController controller(Activity activity) throws Exception {
    return (PreviewController) field(activity, "controller");
  }

  private PreviewController.Snapshot waitPhase(Activity activity, String phase, long timeout)
      throws Exception {
    long deadline = System.currentTimeMillis() + timeout;
    PreviewController.Snapshot last = controller(activity).snapshot();
    while (System.currentTimeMillis() < deadline) {
      last = controller(activity).snapshot();
      if (last.phase().equals(phase)) return last;
      if (last.phase().equals("error") && !phase.equals("error"))
        throw new Exception(last.message());
      Thread.sleep(50);
    }
    throw new Exception("Timed out waiting for " + phase + ", last=" + last);
  }

  private Activity open(List<String> ids, int index) {
    return startActivitySync(
        new Intent(getTargetContext(), PreviewActivity.class)
            .putExtra("id", ids.get(index))
            .putStringArrayListExtra("ids", new ArrayList<>(ids))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
  }

  private void invoke(Activity activity, String method, int argument) throws Exception {
    Method m = activity.getClass().getDeclaredMethod(method, int.class);
    m.setAccessible(true);
    runOnMainSync(
        () -> {
          try {
            m.invoke(activity, argument);
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
        });
  }

  private void close(Activity activity) throws Exception {
    PreviewController controller = controller(activity);
    runOnMainSync(activity::finish);
    long deadline = System.currentTimeMillis() + 5000;
    while (System.currentTimeMillis() < deadline
        && (!activity.isDestroyed()
            || ((Thread) field(controller, "thread")).isAlive()
            || !((ExecutorService) field(controller, "imageWorker")).isTerminated()))
      Thread.sleep(50);
    check(
        activity.isDestroyed() && !((Thread) field(controller, "thread")).isAlive(),
        "closing activity ends player thread");
    check(
        field(controller, "player") == null
            && field(controller, "loading") == null
            && field(controller, "surface") == null,
        "closing clears player, input task and surface references");
    ImageView view = (ImageView) field(activity, "image");
    check(view.getDrawable() == null, "closing detaches displayed bitmap");
  }

  private JSONObject fixture(Store store, String filename, String mime) throws Exception {
    Context c = getTargetContext();
    Media media = new Media(c, store);
    Uri uri = media.create("preview-" + System.nanoTime() + "-" + filename, mime, "未分组");
    try (InputStream in = new FileInputStream(arguments.getString("fixtures") + "/" + filename);
        OutputStream out = c.getContentResolver().openOutputStream(uri, "wt")) {
      byte[] buffer = new byte[65536];
      int count;
      while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
    }
    media.publish(uri);
    media.scan();
    return store.query("SELECT * FROM assets WHERE uri=?", uri.toString()).get(0);
  }

  private String hash(JSONObject asset, Store store) throws Exception {
    try (InputStream in = new Media(getTargetContext(), store).open(asset)) {
      return Core.hash(in).sha256();
    }
  }

  private int fdCount() {
    String[] names = new File("/proc/self/fd").list();
    return names == null ? -1 : names.length;
  }

  @Override
  public void onStart() {
    Bundle report = new Bundle();
    try (Store store = new Store(getTargetContext())) {
      if (arguments.containsKey("permission")) {
        permission(store);
        return;
      }
      JSONObject large = fixture(store, "large.png", "image/png"),
          audio = fixture(store, "tone.wav", "audio/wav"),
          video = fixture(store, "clip.mp4", "video/mp4"),
          animated = fixture(store, "animation.gif", "image/gif"),
          bad = fixture(store, "invalid.png", "image/png");
      String imageHash = hash(large, store),
          audioHash = hash(audio, store),
          videoHash = hash(video, store);
      List<String> ids =
          List.of(
              large.getString("id"),
              audio.getString("id"),
              video.getString("id"),
              animated.getString("id"),
              bad.getString("id"));
      Activity image = open(ids, 0);
      PreviewController.Snapshot loaded = waitPhase(image, "image", 10000);
      check(
          loaded.width() == 2048 && loaded.height() == 1365,
          "6000x4000 image decodes to bounded 2048x1365 preview");
      ImageView display = (ImageView) field(image, "image");
      check(
          display.getDrawable() instanceof BitmapDrawable,
          "image is actually attached to native ImageView");
      Bitmap bitmap = ((BitmapDrawable) display.getDrawable()).getBitmap();
      check(
          bitmap.getAllocationByteCount() <= 2048 * 2048 * 4,
          "decoded bitmap allocation stays within declared pixel cap");
      check(
          loaded.message().contains("最长2048px"),
          "UI discloses preview resolution limit");
      checkMediaFrame(
          image,
          "image",
          "image",
          "image-preview.png",
          "rendered image preview contains synthetic colors on screen");
      waitForFocus(image);
      ActivityMonitor rotation = addMonitor(PreviewActivity.class.getName(), null, false);
      runOnMainSync(
          () ->
              image.setRequestedOrientation(
                  image.getResources().getConfiguration().orientation
                          == android.content.res.Configuration.ORIENTATION_LANDSCAPE
                      ? ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                      : ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE));
      Activity rotated = replacement(rotation, image);
      removeMonitor(rotation);
      check(rotated != null && rotated != image, "rotation recreates native viewer");
      waitPhase(rotated, "image", 10000);
      check(
          image.isDestroyed() && ((ImageView) field(image, "image")).getDrawable() == null,
          "rotation releases prior displayed image");
      close(rotated);

      Activity music = open(ids, 1);
      waitPhase(music, "ready", 10000);
      long deadline = System.currentTimeMillis() + 5000;
      while (System.currentTimeMillis() < deadline && controller(music).snapshot().position() < 400)
        Thread.sleep(100);
      check(
          controller(music).snapshot().playing() && controller(music).snapshot().position() >= 400,
          "audio playback progress advances on platform MediaPlayer");
      runOnMainSync(
          () -> {
            try {
              controller(music).pause();
            } catch (Exception e) {
              throw new RuntimeException(e);
            }
          });
      Thread.sleep(400);
      int paused = controller(music).snapshot().position();
      Thread.sleep(500);
      check(
          !controller(music).snapshot().playing()
              && Math.abs(controller(music).snapshot().position() - paused) < 200,
          "pause holds audio position");
      runOnMainSync(
          () -> {
            try {
              controller(music).seek(3000);
            } catch (Exception e) {
              throw new RuntimeException(e);
            }
          });
      deadline = System.currentTimeMillis() + 5000;
      while (System.currentTimeMillis() < deadline
          && Math.abs(controller(music).snapshot().position() - 3000) > 500) Thread.sleep(100);
      check(
          Math.abs(controller(music).snapshot().position() - 3000) <= 500
              && !controller(music).snapshot().playing(),
          "seek locates paused audio without auto-start");
      runOnMainSync(
          () -> {
            try {
              controller(music).toggle();
            } catch (Exception e) {
              throw new RuntimeException(e);
            }
          });
      waitPhase(music, "ended", 10000);
      check(!controller(music).snapshot().playing(), "audio completion reaches ended state");
      runOnMainSync(
          () -> {
            try {
              controller(music).toggle();
            } catch (Exception e) {
              throw new RuntimeException(e);
            }
          });
      waitPhase(music, "ready", 5000);
      deadline = System.currentTimeMillis() + 3000;
      while (System.currentTimeMillis() < deadline && !controller(music).snapshot().playing())
        Thread.sleep(100);
      check(
          controller(music).snapshot().playing() && controller(music).snapshot().position() < 2000,
          "completed audio can replay from beginning");
      close(music);

      Activity movie = open(ids, 2);
      waitPhase(movie, "ready", 10000);
      deadline = System.currentTimeMillis() + 5000;
      while (System.currentTimeMillis() < deadline && controller(movie).snapshot().position() < 500)
        Thread.sleep(100);
      check(
          controller(movie).snapshot().playing()
              && controller(movie).snapshot().width() == 320
              && controller(movie).snapshot().height() == 180,
          "video decodes native 320x180 stream and advances");
      takeScreenshot("video-playing.png");
      Bitmap screenshot = getUiAutomation().takeScreenshot();
      check(screenshot != null, "video frame can be captured from real surface");
      if (screenshot != null) {
        int colorful = 0;
        for (int y = screenshot.getHeight() / 3; y < screenshot.getHeight() * 2 / 3; y += 8)
          for (int x = screenshot.getWidth() / 4; x < screenshot.getWidth() * 3 / 4; x += 8) {
            int color = screenshot.getPixel(x, y);
            int r = (color >> 16) & 255, g = (color >> 8) & 255, b = color & 255;
            if (Math.max(r, Math.max(g, b)) - Math.min(r, Math.min(g, b)) > 70) colorful++;
          }
        check(colorful > 30, "rendered video surface contains synthetic color frames");
        screenshot.recycle();
      }
      int beforeStop = controller(movie).snapshot().position();
      Activity covering =
          startActivitySync(
              new Intent(getTargetContext(), MainActivity.class)
                  .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      deadline = System.currentTimeMillis() + 5000;
      while (System.currentTimeMillis() < deadline && field(controller(movie), "player") != null)
        Thread.sleep(50);
      check(
          field(controller(movie), "player") == null && field(movie, "source") == null,
          "background transition releases player and source URI");
      runOnMainSync(covering::finish);
      waitPhase(movie, "ready", 10000);
      check(
          !controller(movie).snapshot().playing()
              && controller(movie).snapshot().position() >= Math.max(0, beforeStop - 500),
          "returning from background restores position while staying paused");
      waitForFocus(movie);
      checkMediaFrame(
          movie,
          "video",
          "ready",
          "video-background-paused.png",
          "background return displays a paused video frame");
      ActivityMonitor videoRotation = addMonitor(PreviewActivity.class.getName(), null, false);
      runOnMainSync(
          () ->
              movie.setRequestedOrientation(
                  movie.getResources().getConfiguration().orientation
                          == android.content.res.Configuration.ORIENTATION_LANDSCAPE
                      ? ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                      : ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE));
      Activity turned = replacement(videoRotation, movie);
      removeMonitor(videoRotation);
      check(turned != null && turned != movie, "video rotation recreates viewer");
      waitPhase(turned, "ready", 10000);
      waitForFocus(turned);
      check(
          !controller(turned).snapshot().playing()
              && controller(turned).snapshot().position() >= Math.max(0, beforeStop - 500),
          "rotation preserves paused playback position after lifecycle stop");
      checkMediaFrame(
          turned,
          "video",
          "ready",
          "video-rotated-paused.png",
          "rotation restores a visible paused video frame");
      check(
          field(controller(movie), "player") == null,
          "video rotation releases prior native player");
      runOnMainSync(
          () -> {
            try {
              controller(turned).seek(4500);
            } catch (Exception e) {
              throw new RuntimeException(e);
            }
          });
      deadline = System.currentTimeMillis() + 5000;
      while (System.currentTimeMillis() < deadline
          && Math.abs(controller(turned).snapshot().position() - 4500) > 750) Thread.sleep(100);
      check(
          Math.abs(controller(turned).snapshot().position() - 4500) <= 750,
          "video seek locates requested timestamp");
      runOnMainSync(
          () -> {
            try {
              controller(turned).toggle();
            } catch (Exception e) {
              throw new RuntimeException(e);
            }
          });
      waitPhase(turned, "ended", 6000);
      check(!controller(turned).snapshot().playing(), "video completion reaches ended state");
      close(turned);

      Activity gif = open(ids, 3);
      waitPhase(gif, "image", 10000);
      check(
          ((ImageView) field(gif, "image")).getDrawable() instanceof android.graphics.drawable.AnimatedImageDrawable,
          "animated GIF uses platform animated drawable");
      close(gif);
      Activity unsupported = open(ids, 4);
      waitPhase(unsupported, "error", 10000);
      check(
          ((android.widget.Button) field(unsupported, "system")).isEnabled(),
          "unsupported bytes show enabled system-open fallback");
      close(unsupported);
      // MediaStore can reclassify corrupt bytes during a scan. Remove the valid test GIF for the missing-file case.
      if (getTargetContext().getContentResolver().delete(Uri.parse(animated.getString("uri")), null, null) != 1)
        throw new java.io.IOException("Could not remove the synthetic GIF for the missing-file check");
      Activity missing = open(ids, 3);
      waitPhase(missing, "error", 10000);
      check(
          controller(missing).snapshot().message().contains("缺失"),
          "missing source fails without crashing");
      close(missing);

      Activity switching = open(ids, 0);
      invoke(switching, "move", 1);
      invoke(switching, "move", 1);
      waitPhase(switching, "ready", 10000);
      check(
          field(switching, "mime").equals("video/mp4"),
          "rapid switching ignores stale image and audio results");
      close(switching);
      Activity focusSwitch = open(ids, 1);
      waitPhase(focusSwitch, "ready", 10000);
      PreviewController focusController = controller(focusSwitch);
      long oldGeneration =
          ((java.util.concurrent.atomic.AtomicLong) field(focusController, "generation")).get();
      Method focusChange =
          PreviewController.class.getDeclaredMethod("focusChanged", long.class, int.class);
      focusChange.setAccessible(true);
      invoke(focusSwitch, "move", 1);
      java.util.concurrent.CountDownLatch switchingStarted =
          new java.util.concurrent.CountDownLatch(1);
      ((android.os.Handler) field(focusController, "worker")).post(switchingStarted::countDown);
      if (!switchingStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
        throw new Exception("switch worker timed out");
      ((android.os.Handler) field(focusController, "worker"))
          .post(
              () -> {
                try {
                  focusChange.invoke(
                      focusController, oldGeneration, android.media.AudioManager.AUDIOFOCUS_LOSS);
                } catch (Exception e) {
                  throw new RuntimeException(e);
                }
              });
      waitPhase(focusSwitch, "ready", 10000);
      long focusDeadline = System.currentTimeMillis() + 4000;
      while (System.currentTimeMillis() < focusDeadline
          && !controller(focusSwitch).snapshot().playing()) Thread.sleep(100);
      check(
          controller(focusSwitch).snapshot().playing(),
          "stale audio-focus loss cannot stop the newly selected video");
      android.graphics.SurfaceTexture detachedTexture = new android.graphics.SurfaceTexture(false);
      android.view.Surface releasedSurface = new android.view.Surface(detachedTexture);
      releasedSurface.release();
      detachedTexture.release();
      android.view.Surface replacement = (android.view.Surface) field(focusController, "surface");
      if (replacement == null || !replacement.isValid())
        throw new Exception("valid display Surface required for replacement race");
      // The invalid event queues fail() behind an already queued valid SurfaceHolder event.
      java.util.concurrent.CountDownLatch surfaceEvents =
          new java.util.concurrent.CountDownLatch(1);
      ((android.os.Handler) field(focusController, "worker"))
          .post(
              () -> {
                focusController.surface(releasedSurface);
                focusController.surface(replacement);
                surfaceEvents.countDown();
              });
      if (!surfaceEvents.await(5, java.util.concurrent.TimeUnit.SECONDS))
        throw new Exception("surface events timed out");
      waitPhase(focusSwitch, "error", 5000);
      Object remainingPlayer = field(focusController, "player");
      android.view.Surface remainingSurface =
          (android.view.Surface) field(focusController, "surface");
      JSONObject surfaceObservation =
          new JSONObject()
              .put(
                  "forced_order",
                  "invalid surface; valid SurfaceHolder replacement; queued fail callback")
              .put("phase", focusController.snapshot().phase())
              .put("player_null", remainingPlayer == null)
              .put("surface_null", remainingSurface == null)
              .put("same_released_instance", remainingSurface == releasedSurface)
              .put("same_valid_replacement", remainingSurface == replacement)
              .put("surface_valid", remainingSurface != null && remainingSurface.isValid())
              .put(
                  "old_must_be_null_predicate",
                  remainingPlayer == null && remainingSurface == null);
      try (OutputStream out =
          new java.io.FileOutputStream(
              new File(
                  getTargetContext().getExternalFilesDir(null),
                  "released-surface-observation.json"))) {
        out.write(surfaceObservation.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
      }
      check(
          remainingPlayer == null
              && remainingSurface != releasedSurface
              && (remainingSurface == null || remainingSurface.isValid()),
          "released Surface fails visibly, releases player and retains only a valid replacement");
      invoke(focusSwitch, "move", 0);
      java.util.concurrent.CountDownLatch loadedAgain = new java.util.concurrent.CountDownLatch(1);
      ((android.os.Handler) field(focusController, "worker")).post(loadedAgain::countDown);
      if (!loadedAgain.await(5, java.util.concurrent.TimeUnit.SECONDS))
        throw new Exception("reload worker timed out");
      waitPhase(focusSwitch, "ready", 10000);
      long resumedDeadline = System.currentTimeMillis() + 4000;
      while (System.currentTimeMillis() < resumedDeadline && !focusController.snapshot().playing())
        Thread.sleep(100);
      check(
          focusController.snapshot().playing(),
          "new video playback works after released Surface failure");
      close(focusSwitch);

      int before = fdCount();
      for (int i = 0; i < 8; i++) {
        Activity activity = open(ids, i % 3);
        if (i % 3 == 0 && i < 6) {
          close(activity);
        } else {
          waitPhase(activity, i % 3 == 0 ? "image" : "ready", 10000);
          close(activity);
        }
      }
      Thread.sleep(500);
      int after = fdCount();
      check(
          before >= 0 && after <= before + 5,
          "eight open-close cycles do not grow file descriptors (" + before + " -> " + after + ")");
      check(
          hash(large, store).equals(imageHash)
              && hash(audio, store).equals(audioHash)
              && hash(video, store).equals(videoHash),
          "image/audio/video original SHA-256 remains unchanged");
      Media media = new Media(getTargetContext(), store);
      media.copy(large.getString("id"), "Preview-Fallback-A");
      media.copy(large.getString("id"), "Preview-Fallback-B");
      String firstCopy =
          store
              .query(
                  "SELECT uri FROM copies WHERE asset=? AND group_name='Preview-Fallback-A'",
                  large.getString("id"))
              .get(0)
              .getString("uri");
      getTargetContext().getContentResolver().delete(Uri.parse(large.getString("uri")), null, null);
      getTargetContext().getContentResolver().delete(Uri.parse(firstCopy), null, null);
      Activity fallbackCopy = open(ids, 0);
      waitPhase(fallbackCopy, "image", 10000);
      String expected =
          store
              .query(
                  "SELECT uri FROM copies WHERE asset=? AND group_name='Preview-Fallback-B'",
                  large.getString("id"))
              .get(0)
              .getString("uri");
      check(
          field(fallbackCopy, "source").toString().equals(expected),
          "viewer skips missing primary and first copy to open a readable group copy");
      close(fallbackCopy);

      report.putString("stream", "PASS " + checks + " native preview assertions\n");
      finish(-1, report);
    } catch (Exception error) {
      try {
        takeScreenshot("failure-before-finish.png");
      } catch (Exception ignored) {
      }
      report.putString(
          "stream", "FAIL " + error.getClass().getSimpleName() + ": " + error.getMessage() + "\n");
      finish(1, report);
    }
  }

  private void checkMediaFrame(
      Activity activity, String viewField, String phase, String name, String assertion)
      throws Exception {
    long deadline = System.currentTimeMillis() + 5000;
    boolean visible = false;
    while (System.currentTimeMillis() < deadline) {
      android.graphics.Rect bounds = new android.graphics.Rect();
      runOnMainSync(
          () -> {
            try {
              ((android.view.View) field(activity, viewField)).getGlobalVisibleRect(bounds);
            } catch (Exception error) {
              throw new RuntimeException(error);
            }
          });
      Bitmap screenshot = getUiAutomation().takeScreenshot();
      if (screenshot != null) {
        int colorful = 0;
        int left = Math.max(0, bounds.left), right = Math.min(screenshot.getWidth(), bounds.right);
        int top = Math.max(0, bounds.top), bottom = Math.min(screenshot.getHeight(), bounds.bottom);
        for (int y = top; y < bottom; y += 8)
          for (int x = left; x < right; x += 8) {
            int color = screenshot.getPixel(x, y);
            int r = (color >> 16) & 255, g = (color >> 8) & 255, b = color & 255;
            if (Math.max(r, Math.max(g, b)) - Math.min(r, Math.min(g, b)) > 70) colorful++;
          }
        if (colorful > 30 && phase.equals(controller(activity).snapshot().phase())) {
          File file = new File(getTargetContext().getExternalFilesDir(null), name);
          try (OutputStream out = new java.io.FileOutputStream(file)) {
            screenshot.compress(Bitmap.CompressFormat.PNG, 100, out);
          }
          visible = true;
        }
        screenshot.recycle();
        if (visible) break;
      }
      Thread.sleep(100);
    }
    check(visible, assertion);
  }

  private void waitForFocus(Activity activity) throws Exception {
    long deadline = System.currentTimeMillis() + 10000;
    java.util.concurrent.atomic.AtomicBoolean focused =
        new java.util.concurrent.atomic.AtomicBoolean();
    while (System.currentTimeMillis() < deadline) {
      runOnMainSync(
          () -> focused.set(activity.hasWindowFocus() && !activity.isChangingConfigurations()));
      if (focused.get()) {
        waitForIdleSync();
        return;
      }
      Thread.sleep(100);
    }
    throw new Exception("Viewer did not regain foreground focus before rotation request");
  }

  private Activity replacement(ActivityMonitor monitor, Activity original) throws Exception {
    long deadline = System.currentTimeMillis() + 10000;
    while (System.currentTimeMillis() < deadline) {
      Activity candidate = waitForMonitorWithTimeout(monitor, 1000);
      if (candidate != null && candidate != original) return candidate;
      if (candidate == original) {
        Bundle info = new Bundle();
        info.putString(
            "stream", "INFO: ignored resumed original viewer while awaiting rotated instance\n");
        sendStatus(0, info);
        Thread.sleep(50);
      }
    }
    return null;
  }

  private void takeScreenshot(String name) throws Exception {
    Bitmap screenshot = getUiAutomation().takeScreenshot();
    if (screenshot == null) return;
    File file = new File(getTargetContext().getExternalFilesDir(null), name);
    try (OutputStream out = new java.io.FileOutputStream(file)) {
      screenshot.compress(Bitmap.CompressFormat.PNG, 100, out);
    }
    screenshot.recycle();
  }

  private void permission(Store store) throws Exception {
    Context context = getTargetContext();
    String mode = arguments.getString("permission");
    String id;
    if (mode.equals("prepare")) {
      List<JSONObject> found = new ArrayList<>();
      long deadline = System.currentTimeMillis() + 10000;
      while (System.currentTimeMillis() < deadline) {
        new Media(context, store).scan();
        found =
            store.query("SELECT id FROM assets WHERE name='preview-foreign.png' AND available=1");
        if (!found.isEmpty()) break;
        Thread.sleep(100);
      }
      check(found.size() == 1, "foreign permission fixture indexed with grant");
      id = found.get(0).getString("id");
      context.getSharedPreferences("preview-acceptance", 0).edit().putString("id", id).commit();
      Activity activity = open(List.of(id), 0);
      waitPhase(activity, "image", 10000);
      close(activity);
    } else {
      id = context.getSharedPreferences("preview-acceptance", 0).getString("id", "");
      Activity activity = open(List.of(id), 0);
      waitPhase(activity, "error", 10000);
      check(
          field(controller(activity), "player") == null
              && ((ImageView) field(activity, "image")).getDrawable() == null,
          "revoked permission releases source and shows error without stale image");
      close(activity);
    }
    Bundle result = new Bundle();
    result.putString("stream", "PASS permission " + mode + "\n");
    finish(-1, result);
  }
}
