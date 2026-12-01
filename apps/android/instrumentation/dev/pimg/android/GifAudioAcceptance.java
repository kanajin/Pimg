package dev.pimg.android;

import android.app.*;
import android.content.*;
import android.graphics.Bitmap;
import android.graphics.drawable.*;
import android.os.*;
import android.widget.*;
import java.io.*;
import java.lang.reflect.Field;
import java.util.*;
import org.json.*;

/** Only the GIF and MP3/FLAC changes: no remote server or personal files. */
public final class GifAudioAcceptance extends AudioAcceptance {
  Object field(Object object, String name) throws Exception {
    Field field = object.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return field.get(object);
  }

  PreviewActivity preview(List<String> ids) {
    return (PreviewActivity) startActivitySync(new Intent(context, PreviewActivity.class)
        .putExtra("id", ids.get(0)).putStringArrayListExtra("ids", new ArrayList<>(ids))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
  }

  ImageView image(PreviewActivity activity) throws Exception {
    PreviewController controller = (PreviewController) field(activity, "controller");
    long end = SystemClock.elapsedRealtime() + 10000;
    while (SystemClock.elapsedRealtime() < end) {
      if (controller.snapshot().phase().equals("error")) throw new IOException(controller.snapshot().message());
      if (controller.snapshot().phase().equals("image")) return (ImageView) field(activity, "image");
      SystemClock.sleep(50);
    }
    throw new IOException("GIF preview timed out");
  }

  void gif() throws Exception {
    String id = fixture("animation.gif", "image/gif");
    String original = hash(store.asset(id).getString("uri"));
    String png = fixture("still.png", "image/png");
    PreviewActivity activity = preview(List.of(id, png));
    AnimatedImageDrawable first = null;
    try {
      ImageView view = image(activity);
      check(view.getDrawable() instanceof AnimatedImageDrawable, "GIF uses the system animated decoder");
      first = (AnimatedImageDrawable) view.getDrawable();
      check(first.isRunning(), "GIF starts in the foreground");
      check(first.getIntrinsicWidth() <= 2048 && first.getIntrinsicHeight() <= 2048, "GIF obeys preview size limit");
      int[] location = new int[2];
      runOnMainSync(() -> view.getLocationOnScreen(location));
      Set<Integer> pixels = new HashSet<>();
      for (int i = 0; i < 12; i++) {
        Bitmap screenshot = getUiAutomation().takeScreenshot();
        pixels.add(screenshot.getPixel(location[0] + view.getWidth()/2, location[1] + view.getHeight()/2));
        if (i == 0) try (OutputStream out = new FileOutputStream(new File(context.getExternalFilesDir(null), "gif-frame.png"))) {
          screenshot.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
        screenshot.recycle();
        SystemClock.sleep(110);
      }
      check(pixels.size() > 1, "actual GIF screen pixels change across frames");
      runOnMainSync(() -> { callActivityOnPause(activity); callActivityOnStop(activity); });
      check(!first.isRunning() && first.getCallback() == null && view.getDrawable() == null,
          "background stops animation and releases the view callback");
      check(field(field(activity, "controller"), "loading") == null, "background releases source FD ownership");
      runOnMainSync(() -> { callActivityOnStart(activity); callActivityOnResume(activity); });
      AnimatedImageDrawable resumed = (AnimatedImageDrawable) image(activity).getDrawable();
      check(resumed != first && resumed.isRunning(), "foreground reopens GIF after resources were released");
      java.lang.reflect.Method move = PreviewActivity.class.getDeclaredMethod("move", int.class);
      move.setAccessible(true);
      runOnMainSync(() -> { try { move.invoke(activity, 1); } catch (Exception e) { throw new RuntimeException(e); } });
      check(image(activity).getDrawable() instanceof BitmapDrawable, "switching GIF to PNG still displays a static image");
      check(!resumed.isRunning() && resumed.getCallback() == null, "switching stops the previous GIF");
    } finally { runOnMainSync(activity::finish); waitForIdleSync(); }
    check(hash(store.asset(id).getString("uri")).equals(original), "GIF viewing never rewrites the source");
    PreviewActivity reopened = preview(List.of(id));
    AnimatedImageDrawable finalAnimation = (AnimatedImageDrawable) image(reopened).getDrawable();
    runOnMainSync(reopened::finish);
    waitForIdleSync();
    long closedBy = SystemClock.elapsedRealtime() + 5000;
    while (!reopened.isDestroyed() && SystemClock.elapsedRealtime() < closedBy) SystemClock.sleep(50);
    check(reopened.isDestroyed(), "closed preview activity reaches onDestroy");
    check(!finalAnimation.isRunning() && finalAnimation.getCallback() == null, "closing a GIF stops playback");
  }

  void audio(String format) throws Exception {
    File work = new File(context.getExternalFilesDir(null), "audio-output");
    work.mkdirs();
    JSONArray ranges = new JSONArray().put(clip("synthetic", 200, 800)).put(clip("synthetic", 1200, 1800));
    File pcm = new File(work, "reference.wav");
    AudioEngine.render(List.of(file("source.wav"), file("source.wav")), ranges, pcm);
    {
      File encoded = new File(work, "encoded." + format);
      JSONObject report = AudioFileEncoding.encode(format, pcm, encoded);
      try (FileWriter writer = new FileWriter(new File(work, format + "-encoding.json"))) { writer.write(report.toString(2)); }
      android.media.MediaExtractor extractor = new android.media.MediaExtractor();
      try {
        extractor.setDataSource(encoded.getPath());
        try (FileWriter writer = new FileWriter(new File(work, format + "-extractor.txt"))) {
          writer.write(extractor.getTrackFormat(0).toString());
        }
      } finally { extractor.release(); }
      AudioEngine.Info info = AudioEngine.inspect(encoded);
      check(AudioFileEncoding.matches(format, encoded, info) && info.rate() == 48000 && info.channels() == 2,
          format + " output is a real 48kHz stereo stream");
      check(Math.abs(info.durationMs() - 1200) <= (format.equals("mp3") ? 100 : 1), format + " duration stays within declared limit");
      AudioEngine.render(List.of(encoded), new JSONArray().put(clip("decoded", 0, 1200)), new File(work, "decoded-" + format + ".wav"));
      check(new File(work, "decoded-" + format + ".wav").length() == 230444, format + " output actually decodes on Android");
      try {
        Thread.currentThread().interrupt();
        rejects(() -> AudioFileEncoding.encode(format, pcm, new File(work, "canceled." + format)), format + " encoding honors cancellation");
      } finally { Thread.interrupted(); }
      String id = fixture("source." + format, AudioFileEncoding.mime(format));
      media.copy(id, "Audio-second-" + format);
      List<String> groups = store.groups(id);
      String original = hash(store.asset(id).getString("uri"));
      JSONArray clips = new JSONArray().put(clip(id, 200, 800)).put(clip(id, 1200, 1800));
      JSONObject added = edit.prepare(clips, false, format);
      edit.run(added, false);
      JSONObject saved = payload(added);
      String addedId = saved.getString("new_id");
      check(!addedId.equals(id) && store.groups(addedId).equals(groups)
          && store.asset(addedId).getString("tags").equals(store.asset(id).getString("tags")), format + " save-as inherits groups/tags with a new ID");
      check(store.asset(addedId).getString("name").endsWith("." + format)
          && store.asset(addedId).getString("mime").equals(AudioFileEncoding.mime(format)), format + " extension and MIME agree");
      copies(addedId, saved.getString("new_hash"), format + " save-as creates identical physical copies");
      check(hash(store.asset(id).getString("uri")).equals(original), format + " save-as leaves original untouched");
      JSONObject overwrite = edit.prepare(clips, true);
      edit.run(overwrite, false);
      copies(id, payload(overwrite).getString("new_hash"), format + " overwrite updates all physical group copies");
      check(store.groups(id).equals(groups) && store.asset(id).getString("tags").equals("[\"audio-tag\"]"), format + " overwrite keeps ID/groups/tags");
      edit.run(overwrite, true);
      copies(id, original, format + " old-version recovery restores exact original bytes");
    }
    if (format.equals("flac")) {
      check(!AudioFileEncoding.matches("flac", file("source.wav"),
          new AudioEngine.Info(48000, 2, 2000, 0, 0, false, "audio/raw")),
          "raw PCM MIME without a FLAC container never passes format validation");
      return;
    }
    String fake = fixture("fake.mp3", "audio/mpeg");
    rejects(() -> edit.prepare(new JSONArray().put(clip(fake, 0, 500)), true), "WAV renamed to MP3 is rejected before overwrite");
    cancelFailed();
  }

  @Override public void onStart() {
    context = getTargetContext();
    store = new Store(context);
    media = new Media(context, store);
    edit = new AudioEdit(context, store);
    StringWriter failures = new StringWriter();
    try {
      for (Work work : List.<Work>of(this::gif, () -> audio("flac"), () -> audio("mp3"))) {
        try { work.run(); } catch (Throwable error) { error.printStackTrace(new PrintWriter(failures)); }
      }
      output(failures.toString().isEmpty() ? "PASS " + checks + " GIF/MP3/FLAC assertions" : "FAIL " + failures);
    } finally { store.close(); }
  }
}
