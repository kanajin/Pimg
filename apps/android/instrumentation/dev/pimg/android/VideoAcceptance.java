package dev.pimg.android;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.media.*;
import android.net.Uri;
import android.os.*;
import java.io.*;
import java.util.*;
import org.json.*;

/** Real API34 codec, pixels, timestamp and multi-copy transaction checks on synthetic media. */
public final class VideoAcceptance extends AudioAcceptance {
  VideoEdit video;
  File root;

  void json(String name, JSONObject value) throws Exception {
    try (FileOutputStream out = new FileOutputStream(new File(root, name))) {
      out.write(value.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
  }

  JSONObject full(String id, String name, long start, long end) throws Exception {
    VideoInfo.Info info = VideoInfo.inspect(file(name));
    return clip(id, start, end)
        .put("x", 0)
        .put("y", 0)
        .put("width", info.displayWidth())
        .put("height", info.displayHeight());
  }

  int pixel(File file, long us, int x, int y) throws Exception {
    try (MediaMetadataRetriever reader = new MediaMetadataRetriever()) {
      reader.setDataSource(file.getPath());
      Bitmap frame = reader.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST);
      if (frame == null) throw new IOException("No decoded video frame");
      try {
        return frame.getPixel(
            Math.min(x, frame.getWidth() - 1), Math.min(y, frame.getHeight() - 1));
      } finally {
        frame.recycle();
      }
    }
  }

  void color(File file, long us, int x, int y, String name) throws Exception {
    int c = pixel(file, us, x, y), r = Color.red(c), g = Color.green(c), b = Color.blue(c);
    boolean ok =
        switch (name) {
          case "white" -> r > 200 && g > 200 && b > 200;
          case "blue" -> b > 150 && r < 80 && g < 80;
          case "red" -> r > 150 && g < 80 && b < 80;
          case "cyan" -> g > 150 && b > 150 && r < 80;
          case "yellow" -> r > 150 && g > 150 && b < 80;
          default -> false;
        };
    check(
        ok,
        "decoded "
            + file.getName()
            + " "
            + us
            + "us pixel="
            + r
            + ","
            + g
            + ","
            + b
            + " expected "
            + name);
  }

  JSONObject render(String name, JSONArray clips, List<File> files, int width, int height)
      throws Exception {
    JSONObject report =
        VideoEngine.render(
            files, clips, new File(root, name), width, height, 1000000, 4 * 1024 * 1024);
    json(name + ".json", report);
    return report;
  }

  @Override
  public void onStart() {
    try {
      context = getTargetContext();
      store = new Store(context);
      media = new Media(context, store);
      video = new VideoEdit(context, store);
      root = context.getExternalFilesDir(null);
      JSONArray capabilities = new JSONArray();
      for (MediaCodecInfo codec : new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos()) {
        if (!codec.isEncoder() || !Arrays.asList(codec.getSupportedTypes()).contains("video/avc"))
          continue;
        MediaCodecInfo.EncoderCapabilities modes =
            codec.getCapabilitiesForType("video/avc").getEncoderCapabilities();
        capabilities.put(
            new JSONObject()
                .put("name", codec.getName())
                .put(
                    "cbr",
                    modes.isBitrateModeSupported(
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR))
                .put(
                    "vbr",
                    modes.isBitrateModeSupported(
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)));
      }
      json("video-encoder-capabilities.json", new JSONObject().put("avc_encoders", capabilities));
      if (args.containsKey("permission")) {
        permission(args.getString("permission"));
        return;
      }
      if (args.getString("phase", "").equals("transactions")) {
        transactions();
        output("PASS " + checks + " video transaction assertions");
        return;
      }
      JSONObject formats = new JSONObject();
      for (String name :
          new String[] {"hdr-marked.mp4", "matrix-only.mp4", "sar2.mp4", "audio-offset.mp4"}) {
        MediaExtractor probe = new MediaExtractor();
        try {
          probe.setDataSource(file(name).getPath());
          JSONArray tracks = new JSONArray();
          for (int i = 0; i < probe.getTrackCount(); i++)
            tracks.put(probe.getTrackFormat(i).toString());
          formats.put(name, tracks);
        } finally {
          probe.release();
        }
      }
      json("video-input-formats.json", formats);
      JSONArray resources = new JSONArray();
      fdSnapshot(resources, "video-before");
      JSONObject crop =
          full("probe", "quad24.mp4", 0, 2500)
              .put("x", 160)
              .put("y", 120)
              .put("width", 160)
              .put("height", 120);
      JSONObject first =
          render(
              "video-crop.mp4", new JSONArray().put(crop), List.of(file("quad24.mp4")), 160, 120);
      check(
          first.getLong("frames") == 75, "24fps source becomes 75 frames over actual 2.5 seconds");
      for (long t : new long[] {100000, 1200000, 2300000})
        color(new File(root, "video-crop.mp4"), t, 80, 60, "white");
      render(
          "video-rotation.mp4",
          new JSONArray().put(full("probe", "rotated90.mp4", 0, 1000)),
          List.of(file("rotated90.mp4")),
          240,
          320);
      color(new File(root, "video-rotation.mp4"), 500000, 60, 80, "blue");
      color(new File(root, "video-rotation.mp4"), 500000, 180, 80, "red");
      JSONArray joined =
          new JSONArray()
              .put(full("one", "quad24.mp4", 0, 1000))
              .put(full("two", "second30.mp4", 0, 1000));
      JSONObject concat =
          render(
              "video-concat.mp4",
              joined,
              List.of(file("quad24.mp4"), file("second30.mp4")),
              320,
              240);
      check(
          concat.getLong("frames") == 60,
          "mixed input rates concatenate on 2-second output timeline");
      color(new File(root, "video-concat.mp4"), 500000, 40, 30, "red");
      color(new File(root, "video-concat.mp4"), 1500000, 160, 120, "cyan");
      JSONObject waveform =
          VideoAudio.render(
              List.of(file("quad24.mp4"), file("second30.mp4")),
              joined,
              new File(root, "video-concat.wav"));
      json("video-concat-audio.json", waveform);
      check(
          AudioEngine.inspect(new File(root, "video-concat.wav")).frames() == 96000,
          "mixed audio rate/channel conversion matches concatenated video timeline");
      for (String name : new String[] {"quad24", "audio-offset", "audio-short"}) {
        JSONObject span =
            VideoAudio.render(
                List.of(file(name + ".mp4")),
                new JSONArray().put(full("audio", name + ".mp4", 0, 6000)),
                new File(root, "video-audio-" + name + ".wav"));
        json("video-audio-" + name + ".json", span);
        check(
            AudioEngine.inspect(new File(root, "video-audio-" + name + ".wav")).frames() == 288000,
            "decoded " + name + " uses exact six-second audio timeline");
      }
      File encoded = new File(root, "video-sound.m4a");
      AudioEncoding.encode(new File(root, "video-concat.wav"), encoded);
      VideoEngine.mux(
          new File(root, "video-concat.mp4"),
          encoded,
          new File(root, "video-av.mp4"),
          4 * 1024 * 1024);
      check(
          VideoInfo.inspect(new File(root, "video-av.mp4")).audio(),
          "real MP4 mux includes decodable video and AAC track");
      boolean encodedBudget = false;
      try {
        VideoEngine.render(
            List.of(file("compress-noise.mp4")),
            new JSONArray().put(full("budget", "compress-noise.mp4", 0, 1000)),
            new File(root, "video-small-budget.mp4"),
            640,
            480,
            1000000,
            4096);
      } catch (VideoEngine.BudgetExceeded expected) {
        encodedBudget = true;
      }
      check(
          encodedBudget, "actual encoded packets exceeding finite budget stop before publication");
      rejects(
          () -> VideoInfo.inspect(file("sar2.mp4")),
          "real non-square-pixel fixture rejected before stretching");
      rejects(
          () -> VideoInfo.inspect(file("hdr-marked.mp4")),
          "declared HDR fixture rejected before SDR encoding");
      render(
          "video-vfr.mp4",
          new JSONArray().put(full("vfr", "vfr-gap.mp4", 0, 6000)),
          List.of(file("vfr-gap.mp4")),
          320,
          240);
      check(
          VideoInfo.inspect(new File(root, "video-vfr.mp4")).durationUs() == 6000000,
          "short VFR gap holds preceding frame without speeding time");
      color(new File(root, "video-vfr.mp4"), 3000000, 40, 30, "yellow");
      color(new File(root, "video-vfr.mp4"), 5000000, 40, 30, "red");
      AudioEncoding.encode(
          new File(root, "video-audio-audio-offset.wav"), new File(root, "video-offset-audio.m4a"));
      VideoEngine.mux(
          new File(root, "video-vfr.mp4"),
          new File(root, "video-offset-audio.m4a"),
          new File(root, "video-offset-av.mp4"),
          4 * 1024 * 1024);
      check(
          VideoInfo.inspect(new File(root, "video-offset-av.mp4")).audio(),
          "positive-start audio preserved in actual combined MP4");
      rejects(
          () ->
              render(
                  "video-long-gap.mp4",
                  new JSONArray().put(full("gap", "long-gap.mp4", 0, 6000)),
                  List.of(file("long-gap.mp4")),
                  320,
                  240),
          "over-one-second video gap refuses silent long freeze");
      rejects(
          () ->
              render(
                  "video-missing-start.mp4",
                  new JSONArray().put(full("offset", "video-offset.mp4", 0, 1000)),
                  List.of(file("video-offset.mp4")),
                  320,
                  240),
          "missing initial video image not backfilled from future frame");
      render(
          "video-offset-cut.mp4",
          new JSONArray().put(full("offset", "video-offset.mp4", 200, 1200)),
          List.of(file("video-offset.mp4")),
          320,
          240);
      color(new File(root, "video-offset-cut.mp4"), 500000, 40, 30, "red");
      long cap = 1200000, reserve = VideoEdit.reserve(cap, 800000, 100000);
      check(
          reserve == 3300000,
          "storage reserve includes both measurement-cap files plus PCM and AAC");
      VideoEdit tight =
          new VideoEdit(context, store) {
            @Override
            long available(File dir) {
              return 128L * 1024 * 1024 + reserve - 1;
            }
          };
      rejects(
          () -> tight.space(root, reserve),
          "one byte below actual reservation fails before writing");
      RuntimeException original = new RuntimeException("release A");
      final boolean[] second = {false};
      RuntimeException cleanup =
          VideoGl.cleanup(
              original,
              () -> {
                second[0] = true;
                throw new IllegalStateException("release B");
              });
      check(
          second[0] && cleanup == original && original.getSuppressed().length == 1,
          "cleanup continues and preserves both resource release failures");
      fdSnapshot(resources, "video-after-encodes");
      SystemClock.sleep(1000);
      fdSnapshot(resources, "video-idle-1s");
      json("video-app-resources.json", new JSONObject().put("samples", resources));
      JSONObject fds = resources.getJSONObject(resources.length() - 1).getJSONObject("targets");
      for (Iterator<String> keys = fds.keys(); keys.hasNext(); ) {
        String value = fds.getString(keys.next());
        if (value.contains("pimg-video-fixtures")
            || value.contains("video-crop.mp4")
            || value.contains("video-offset-av.mp4"))
          throw new IOException("Video original/output FD retained: " + value);
      }
      check(
          true,
          "actual original/output descriptors close after sequential codec work; platform pool"
              + " separately observed");
      MediaFormat high = MediaFormat.createVideoFormat("video/avc", 320, 240);
      high.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020);
      rejects(
          () -> VideoInfo.checkSdr(high), "decoder-only BT2020 declaration refuses implicit SDR");
      high.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
      high.setInteger("bit-depth", 10);
      rejects(
          () -> VideoInfo.checkSdr(high), "decoder high bit-depth guard independent of input MIME");
      MediaFormat aperture = MediaFormat.createVideoFormat("video/avc", 320, 240);
      aperture.setInteger(MediaFormat.KEY_CROP_RIGHT, 299);
      rejects(
          () -> VideoInfo.checkGeometry(aperture, 320, 240),
          "unknown clean aperture refuses silent geometry change");
      VideoAudio.Track synthetic =
          new VideoAudio.Track(
              new AudioEngine.Info(48000, 2, 1000, 0, 0, false, "audio/mp4a-latm"), 0);
      VideoAudio.Timeline missing =
          new VideoAudio.Timeline(new ByteArrayOutputStream(), synthetic, 0, 1000);
      rejects(
          () ->
              missing.accept(
                  java.nio.ByteBuffer.allocate(4096).order(java.nio.ByteOrder.LITTLE_ENDIAN), 1024),
          "missing decoder first samples are not relabeled as natural silence");
      VideoAudio.Timeline gap =
          new VideoAudio.Timeline(new ByteArrayOutputStream(), synthetic, 0, 1000);
      gap.accept(java.nio.ByteBuffer.allocate(4096).order(java.nio.ByteOrder.LITTLE_ENDIAN), 0);
      rejects(
          () ->
              gap.accept(
                  java.nio.ByteBuffer.allocate(4096).order(java.nio.ByteOrder.LITTLE_ENDIAN), 2048),
          "internal decoded audio gap does not shift later sound");
      if (args.getString("focused", "").equals("true")) {
        output("PASS " + checks + " focused video assertions");
        return;
      }
      if (args.getString("phase", "").equals("resources")) {
        resourceBatches();
        output("PASS " + checks + " video resource assertions");
        return;
      }
      transactions();
      output("PASS " + checks + " video editing assertions");
    } catch (Throwable error) {
      try {
        JSONArray reports = new JSONArray();
        for (JSONObject task :
            store.query("SELECT * FROM tasks WHERE type='video_edit' AND state!='done'")) {
          JSONObject report = new JSONObject().put("task", task);
          JSONArray files = new JSONArray();
          File[] children = video.directory(task.getString("id")).listFiles();
          if (children != null)
            for (File child : children) {
              files.put(new JSONObject().put("name", child.getName()).put("bytes", child.length()));
              if (child.getName().equals("video-only.mp4") && child.length() < 4 * 1024 * 1024)
                try (InputStream in = new FileInputStream(child);
                    OutputStream out =
                        new FileOutputStream(new File(root, "video-budget-failed.mp4"))) {
                  in.transferTo(out);
                }
            }
          reports.put(report.put("files", files));
        }
        json("video-failed-tasks.json", new JSONObject().put("tasks", reports));
      } catch (Exception diagnostic) {
        error.addSuppressed(diagnostic);
      }
      try {
        shot("video-failure");
      } catch (Exception ignored) {
      }
      Bundle result = new Bundle();
      result.putString("stream", "FAIL " + android.util.Log.getStackTraceString(error));
      finish(Activity.RESULT_CANCELED, result);
    }
  }

  @Override
  void fdSnapshot(JSONArray snapshots, String label) throws Exception {
    super.fdSnapshot(snapshots, label);
    JSONObject snapshot = snapshots.getJSONObject(snapshots.length() - 1);
    JSONObject targets = snapshot.getJSONObject("targets"), fences = new JSONObject();
    for (Iterator<String> keys = targets.keys(); keys.hasNext(); ) {
      String fd = keys.next();
      if (!targets.getString(fd).contains("sync_file")) continue;
      JSONObject fence = new JSONObject();
      try (ParcelFileDescriptor duplicate = ParcelFileDescriptor.fromFd(Integer.parseInt(fd))) {
        android.system.StructPollfd poll = new android.system.StructPollfd();
        poll.fd = duplicate.getFileDescriptor();
        poll.events = (short) android.system.OsConstants.POLLIN;
        fence.put(
            "poll_ready", android.system.Os.poll(new android.system.StructPollfd[] {poll}, 0));
        fence.put("poll_revents", poll.revents);
        try (FileReader reader = new FileReader("/proc/self/fdinfo/" + duplicate.getFd())) {
          char[] data = new char[8192];
          int size = reader.read(data);
          fence.put("fdinfo", size < 0 ? "" : new String(data, 0, size));
        }
      } catch (Exception error) {
        // A framework-owned fence may close between the descriptor snapshot and duplication.
        fence.put("observation_error", error.toString());
      }
      fences.put(fd, fence);
    }
    snapshot.put("sync_fence_details", fences);
  }

  JSONObject fdClasses(JSONObject snapshot) throws Exception {
    JSONObject counts =
        new JSONObject().put("ashmem", 0).put("sync", 0).put("graphics", 0).put("source_output", 0);
    JSONObject targets = snapshot.getJSONObject("targets");
    for (Iterator<String> keys = targets.keys(); keys.hasNext(); ) {
      String value = targets.getString(keys.next()),
          category =
              value.contains("ashmem")
                  ? "ashmem"
                  : value.contains("sync_file")
                      ? "sync"
                      : value.contains("goldfish")
                          ? "graphics"
                          : value.contains("pimg-video-fixtures")
                                  || value.contains("video-resource")
                              ? "source_output"
                              : null;
      if (category != null) counts.put(category, counts.getInt(category) + 1);
    }
    return counts;
  }

  void resourceBatches() throws Exception {
    JSONArray snapshots = new JSONArray(), classes = new JSONArray();
    for (int batch = 0; batch < 3; batch++) {
      for (int repeat = 0; repeat < 3; repeat++)
        VideoEngine.render(
            List.of(file("quad24.mp4")),
            new JSONArray().put(full("resource", "quad24.mp4", 0, 1000)),
            new File(root, "video-resource.mp4"),
            320,
            240,
            1000000,
            4 * 1024 * 1024);
      SystemClock.sleep(1000);
      fdSnapshot(snapshots, "batch-" + (batch + 1) + "-natural-idle-1s");
      // A normal subsequent frame read, not forced GC, private cleanup, or app restart.
      pixel(new File(root, "video-resource.mp4"), 500000, 40, 30);
      SystemClock.sleep(1000);
      fdSnapshot(snapshots, "batch-" + (batch + 1) + "-after-normal-frame-read");
      JSONObject count = fdClasses(snapshots.getJSONObject(snapshots.length() - 1));
      classes.put(count);
      json(
          "video-resource-batches.json",
          new JSONObject()
              .put(
                  "protocol",
                  "three fixed batches; three identical one-second encodes; 1s natural idle; normal"
                      + " frame read; 1s idle")
              .put("snapshots", snapshots)
              .put("classes", classes));
      check(
          count.getInt("source_output") == 0,
          "resource batch " + (batch + 1) + " closes original/output file descriptors");
      long callbacks =
          Thread.getAllStackTraces().keySet().stream()
              .filter(t -> t.isAlive() && t.getName().equals("Pimg-video-frames"))
              .count();
      check(
          callbacks == 0,
          "resource batch " + (batch + 1) + " has no live owned frame callback thread");
    }
    JSONObject before = classes.getJSONObject(1), after = classes.getJSONObject(2);
    check(
        after.getInt("ashmem") <= before.getInt("ashmem")
            && after.getInt("sync") <= before.getInt("sync")
            && after.getInt("graphics") <= before.getInt("graphics"),
        "same-workload final batch does not grow shared/graphics FD classes after normal"
            + " operation");
  }

  void transactions() throws Exception {
    String a = fixture("quad24.mp4", "video/mp4"), b = fixture("second30.mp4", "video/mp4");
    media.copy(a, "Video-second-group");
    String old = store.asset(a).getString("hash"), uri = store.asset(a).getString("uri");
    List<String> groups = store.groups(a);
    try (android.database.sqlite.SQLiteDatabase oldDb =
        android.database.sqlite.SQLiteDatabase.create(null)) {
      oldDb.execSQL("CREATE TABLE tasks(id TEXT,type TEXT,payload TEXT)");
      oldDb.execSQL("INSERT INTO tasks VALUES ('kept','audio_edit','old journal')");
      store.onUpgrade(oldDb, 9, 10);
      try (android.database.Cursor row =
          oldDb.rawQuery("SELECT payload FROM tasks WHERE id='kept'", null)) {
        check(
            row.moveToFirst() && row.getString(0).equals("old journal"),
            "schema9-to10 preserves existing editing journal");
      }
    }
    JSONArray ranges =
        new JSONArray().put(full(a, "quad24.mp4", 500, 1500)).put(full(b, "second30.mp4", 0, 500));
    JSONObject add = video.prepare(ranges, false, 320, 240, 0, true);
    video.run(add, false);
    String added = payload(add).getString("new_id");
    check(
        !added.equals(a)
            && store.groups(added).equals(groups)
            && store.asset(added).getString("tags").equals(store.asset(a).getString("tags")),
        "new MP4 inherits groups/tags with distinct ID");
    copies(added, payload(add).getString("new_hash"), "new MP4 every real group matches");
    check(hash(uri).equals(old), "save-as original bytes unchanged");
    check(
        !new File(video.directory(add.getString("id")), "input-1").exists()
            && new File(video.directory(add.getString("id")), "original").exists(),
        "successful video preparation cleans extra source snapshot while preserving old version");
    JSONObject oversize = video.prepare(ranges, false, 320, 240, 0, false);
    JSONObject oversizePayload = payload(oversize);
    long originalCap = oversizePayload.getLong("output_cap");
    oversizePayload.put("output_cap", oversizePayload.getLong("new_size") - 1);
    video.save(
        oversize.getString("id"),
        oversizePayload,
        "paused",
        "synthetic persisted target lower than actual encoded file");
    rejects(
        () -> video.run(oversize, false),
        "actual encoded MP4 above persisted target cannot publish even with valid SHA");
    check(!payload(oversize).has("created"), "oversized candidate creates no public copy");
    oversizePayload.put("output_cap", originalCap);
    video.save(oversize.getString("id"), oversizePayload, "paused", "");
    video.cancel(oversize.getString("id"));
    JSONObject lowSpace = video.prepare(ranges, true, 320, 240, 0, false);
    final long[] required = {0};
    VideoEdit fullDisk =
        new VideoEdit(context, store) {
          @Override
          void publicationSpace(long bytes) throws IOException {
            required[0] = bytes;
            throw new IOException("synthetic publication space exhausted");
          }
        };
    rejects(
        () -> fullDisk.run(lowSpace, false),
        "space lost after rendering refuses physical publication");
    check(
        required[0]
                == payload(lowSpace).getLong("new_size")
                    * payload(lowSpace).getJSONArray("targets").length()
            && hash(uri).equals(old),
        "publication checks all real copies before touching first original");
    video.cancel(lowSpace.getString("id"));
    JSONObject overwrite = video.prepare(ranges, true, 320, 240, 0, true);
    video.run(overwrite, false);
    check(
        store.asset(a).getString("uri").equals(uri) && store.groups(a).equals(groups),
        "overwrite keeps ID representative URI and all groups");
    copies(a, payload(overwrite).getString("new_hash"), "overwrite all real MP4 copies");
    video.run(overwrite, true);
    copies(a, old, "restore every original MP4 byte");
    JSONObject part = video.prepare(ranges, true, 320, 240, 0, false), p = payload(part);
    JSONArray targets = p.getJSONArray("targets");
    File result = new File(video.directory(part.getString("id")), "edited");
    write(targets.getJSONObject(0).getString("uri"), result, Long.MAX_VALUE);
    write(targets.getJSONObject(1).getString("uri"), result, 4096);
    p.put("phase", "writing")
        .put("writing_uri", targets.getJSONObject(1).getString("uri"))
        .put("writing_rollback", false);
    video.save(part.getString("id"), p, "paused", "synthetic partial video write");
    video.run(part, false);
    copies(a, p.getString("new_hash"), "persisted partial MP4 write resumes safely");
    video.run(part, true);
    JSONObject db = video.prepare(ranges, true, 320, 240, 0, false);
    store
        .getWritableDatabase()
        .execSQL(
            "CREATE TRIGGER fail_video BEFORE UPDATE OF hash ON assets BEGIN SELECT"
                + " RAISE(ABORT,'injected video DB failure'); END");
    rejects(() -> video.run(db, false), "logical commit failure retains video journal");
    store.getWritableDatabase().execSQL("DROP TRIGGER fail_video");
    video.run(db, false);
    copies(a, payload(db).getString("new_hash"), "video DB retry reconciles real copies");
    video.run(db, true);
    JSONObject metadataTask = video.prepare(ranges, true, 320, 240, 0, false);
    VideoEdit denied =
        new VideoEdit(context, store) {
          @Override
          void verifiedPhysical(JSONObject meta, String wanted) throws Exception {
            throw new SecurityException("synthetic metadata update refusal");
          }
        };
    rejects(
        () -> denied.run(metadataTask, false),
        "system MP4 metadata refusal retains recoverable publication");
    video.run(metadataTask, false);
    copies(
        a, payload(metadataTask).getString("new_hash"), "metadata retry completes same MP4 URIs");
    video.run(metadataTask, true);
    JSONObject cancel = video.prepare(ranges, true, 320, 240, 0, false);
    rejects(store::requireNoCrop, "pending video freezes simultaneous library mutation and upload");
    video.cancel(cancel.getString("id"));
    rejects(() -> video.run(cancel, false), "late callback cannot revive canceled video save");
    check(hash(uri).equals(old), "canceled preparation leaves original unchanged");
    check(
        !new File(video.directory(cancel.getString("id")), "edited").exists()
            && new File(video.directory(cancel.getString("id")), "original").exists(),
        "cancellation removes generated output but retains verified old backup");
    store.requireNoCrop();
    JSONObject changed = video.prepare(ranges, true, 320, 240, 0, false);
    try (OutputStream out = context.getContentResolver().openOutputStream(Uri.parse(uri), "wa")) {
      out.write(7);
    }
    rejects(() -> video.run(changed, false), "external video mutation blocks overwrite");
    check(size(uri) == file("quad24.mp4").length() + 1, "external unknown bytes retained");
    write(uri, file("quad24.mp4"), Long.MAX_VALUE);
    video.cancel(changed.getString("id"));
    String noisy = fixture("compress-noise.mp4", "video/mp4");
    String noiseHash = store.asset(noisy).getString("hash");
    rejects(
        () ->
            video.prepare(
                new JSONArray().put(full(noisy, "compress-noise.mp4", 0, 6000)),
                false,
                640,
                480,
                524288,
                true),
        "API34 VBR-only codec explicitly refuses original 640x480 / 512KiB target");
    JSONObject refused =
        store.query("SELECT * FROM tasks WHERE type='video_edit' AND state!='done'").get(0);
    json("video-refused-target.json", payload(refused));
    check(
        hash(store.asset(noisy).getString("uri")).equals(noiseHash)
            && !payload(refused).has("created"),
        "unreachable target preserves original bytes and creates no public file");
    video.cancel(refused.getString("id"));
    // A separate explicit user output-size choice, never an automatic resize after failure.
    JSONObject compressed =
        video.prepare(
            new JSONArray().put(full(noisy, "compress-noise.mp4", 0, 6000)),
            false,
            320,
            240,
            524288,
            true);
    check(
        payload(compressed).getLong("new_size") <= 524288
            && payload(compressed).getLong("new_size") < file("compress-noise.mp4").length(),
        "explicit 320x240 / same 512KiB target succeeds with measured smaller file");
    json("video-compression.json", payload(compressed));
    exportSynthetic(
        new File(video.directory(compressed.getString("id")), "edited"),
        "video-compressed-target.mp4");
    video.run(compressed, false);
    VideoEditActivity activity = openVideo(List.of(a, b));
    runOnMainSync(
        () -> {
          activity.fields.get(0)[1].setText("1.000");
          activity.fields.get(1)[1].setText("0.500");
          activity.outputWidth.setText("320");
          activity.outputHeight.setText("240");
        });
    shot("video-editor");
    runOnMainSync(() -> activity.crop(0));
    long cropDeadline = SystemClock.elapsedRealtime() + 20000;
    while (SystemClock.elapsedRealtime() < cropDeadline
        && (activity.cropDialog == null
            || !activity.cropDialog.isShowing()
            || activity.cropPreview == null)) SystemClock.sleep(100);
    check(
        activity.cropDialog != null
            && activity.cropDialog.isShowing()
            && activity.cropPreview != null,
        "actual bounded crop preview loaded before screenshot");
    android.view.accessibility.AccessibilityNodeInfo node =
        getUiAutomation().getRootInActiveWindow().findAccessibilityNodeInfosByText("视频裁剪框").get(0);
    android.graphics.Rect bounds = new android.graphics.Rect();
    node.getBoundsInScreen(bounds);
    long now = SystemClock.uptimeMillis();
    float x0 = bounds.centerX(),
        y0 = bounds.centerY(),
        x1 = bounds.right - 15,
        y1 = bounds.bottom - 2;
    for (int action :
        new int[] {
          android.view.MotionEvent.ACTION_DOWN,
          android.view.MotionEvent.ACTION_MOVE,
          android.view.MotionEvent.ACTION_UP
        }) {
      android.view.MotionEvent event =
          android.view.MotionEvent.obtain(
              now,
              SystemClock.uptimeMillis(),
              action,
              action == 0 ? x0 : x1,
              action == 0 ? y0 : y1,
              0);
      getUiAutomation().injectInputEvent(event, true);
      event.recycle();
    }
    shot("video-crop-ui");
    click("应用");
    JSONObject selected = activity.clips.getJSONObject(0);
    check(
        selected.getInt("x") >= 155
            && selected.getInt("x") <= 165
            && selected.getInt("y") >= 115
            && selected.getInt("y") <= 125
            && selected.getInt("width") < 170,
        "actual pointer drag updates oriented crop coordinates");
    click("另存为新素材");
    waitText("另存编辑后的视频？");
    shot("video-confirm");
    click("准备保存");
    waitVideo(activity, "视频保存完成");
    shot("video-complete");
    JSONObject uiTask = store.query("SELECT * FROM tasks WHERE id=?", activity.taskId).get(0);
    exportSynthetic(
        new File(video.directory(uiTask.getString("id")), "edited"), "video-ui-result.mp4");
    color(new File(root, "video-ui-result.mp4"), 100000, 160, 120, "white");
    click("完成");
    runOnMainSync(activity::finish);
    foreign();
  }

  void exportSynthetic(File source, String name) throws Exception {
    try (InputStream in = new FileInputStream(source);
        OutputStream out = new FileOutputStream(new File(root, name))) {
      in.transferTo(out);
    }
  }

  VideoEditActivity openVideo(List<String> ids) throws Exception {
    VideoEditActivity activity =
        (VideoEditActivity)
            startActivitySync(
                new Intent(context, VideoEditActivity.class)
                    .putStringArrayListExtra("ids", new ArrayList<>(ids))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    long end = SystemClock.elapsedRealtime() + 15000;
    while (SystemClock.elapsedRealtime() < end && activity.fields.size() != ids.size())
      SystemClock.sleep(100);
    if (activity.fields.size() != ids.size()) throw new IOException("video UI not loaded");
    return activity;
  }

  void waitVideo(VideoEditActivity activity, String text) throws Exception {
    long end = SystemClock.elapsedRealtime() + 90000;
    while (SystemClock.elapsedRealtime() < end) {
      if (activity.status.getText().toString().contains(text)) return;
      SystemClock.sleep(100);
    }
    throw new IOException("Video UI did not complete: " + activity.status.getText());
  }

  void foreign() throws Exception {
    media.scan();
    String id =
        store.query("SELECT id FROM assets WHERE name='video-foreign.mp4'").get(0).getString("id");
    media.copy(id, "Video-foreign-copy");
    String uri = store.asset(id).getString("uri"), before = hash(uri);
    JSONObject task =
        video.prepare(
            new JSONArray().put(full(id, "quad24.mp4", 500, 1500)), true, 320, 240, 0, true);
    check(
        video
            .fileHash(new File(video.directory(task.getString("id")), "original"))
            .equals(video.fileHash(file("gps-video.mp4"))),
        "foreign GPS video backup preserves exact unredacted original bytes");
    VideoEditActivity activity = openVideo(List.of(id));
    runOnMainSync(
        () -> {
          activity.taskId = task.optString("id");
          activity.authorize();
        });
    waitText("Allow");
    shot("video-system-consent");
    click("Deny", "拒绝");
    SystemClock.sleep(200);
    check(hash(uri).equals(before), "normal system refusal preserves foreign video");
    runOnMainSync(activity::authorize);
    click("Allow", "允许");
    waitVideo(activity, "视频保存完成");
    copies(
        id,
        payload(task).getString("new_hash"),
        "system-authorized MP4 overwrite includes original album");
    check(store.asset(id).getString("uri").equals(uri), "foreign video retains URI and ID");
    click("完成");
    video.run(task, true);
    check(hash(uri).equals(before), "foreign video exact original restores");
    check(
        video.hash(video.metadata(uri)).equals(video.fileHash(file("gps-video.mp4"))),
        "GPS video rollback restores physical raw metadata bytes as well as logical content");
    runOnMainSync(activity::finish);
  }

  @Override
  void permission(String phase) throws Exception {
    if (phase.equals("prepare")) {
      String id =
          store
              .query("SELECT id FROM assets WHERE name='video-foreign.mp4'")
              .get(0)
              .getString("id");
      JSONObject task =
          video.prepare(
              new JSONArray().put(full(id, "quad24.mp4", 0, 500)), true, 320, 240, 0, false);
      context
          .getSharedPreferences("video-test", 0)
          .edit()
          .putString("task", task.getString("id"))
          .commit();
    } else {
      String tid = context.getSharedPreferences("video-test", 0).getString("task", "");
      JSONObject task = store.query("SELECT * FROM tasks WHERE id=?", tid).get(0);
      if (phase.equals("denied"))
        rejects(() -> video.run(task, false), "actual video read revocation blocks editing");
      else {
        VideoEditActivity activity = openVideo(List.of(task.getString("asset")));
        runOnMainSync(
            () -> {
              activity.taskId = tid;
              activity.authorize();
            });
        click("Allow", "允许");
        waitVideo(activity, "视频保存完成");
        click("完成");
        video.run(task, true);
        runOnMainSync(activity::finish);
      }
    }
    output("PASS video permission " + phase);
  }
}
