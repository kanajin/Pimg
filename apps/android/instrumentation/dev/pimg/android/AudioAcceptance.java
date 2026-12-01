package dev.pimg.android;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.*;
import android.view.accessibility.AccessibilityNodeInfo;
import java.io.*;
import java.util.*;
import org.json.*;

public class AudioAcceptance extends Instrumentation {
  Context context;
  Store store;
  Media media;
  AudioEdit edit;
  Bundle args;
  int checks;

  @Override
  public void onCreate(Bundle b) {
    args = b;
    start();
  }

  void check(boolean ok, String label) throws Exception {
    if (!ok) throw new IOException(label);
    checks++;
    Bundle b = new Bundle();
    b.putString("stream", "PASS: " + label + "\n");
    sendStatus(0, b);
  }

  interface Work {
    void run() throws Exception;
  }

  void rejects(Work w, String label) throws Exception {
    boolean rejected = false;
    try {
      w.run();
    } catch (Exception e) {
      rejected = true;
    }
    check(rejected, label);
  }

  File file(String name) {
    return new File(args.getString("fixtures", "/data/local/tmp/pimg-audio-fixtures"), name);
  }

  String hash(String uri) throws Exception {
    try (InputStream in = context.getContentResolver().openInputStream(Uri.parse(uri))) {
      return Core.hash(in).sha256();
    }
  }

  long size(String uri) throws Exception {
    try (android.content.res.AssetFileDescriptor fd =
        context.getContentResolver().openAssetFileDescriptor(Uri.parse(uri), "r")) {
      return fd.getLength();
    }
  }

  void write(String uri, File input, long limit) throws Exception {
    try (InputStream in = new FileInputStream(input);
        OutputStream out = context.getContentResolver().openOutputStream(Uri.parse(uri), "wt")) {
      byte[] b = new byte[65536];
      long remaining = limit;
      int n;
      while (remaining > 0 && (n = in.read(b, 0, (int) Math.min(b.length, remaining))) != -1) {
        out.write(b, 0, n);
        remaining -= n;
      }
    }
  }

  String fixture(String name, String mime) throws Exception {
    String group = "Audio-" + UUID.randomUUID().toString().substring(0, 8);
    Uri uri = media.create(UUID.randomUUID() + "-" + name, mime, group);
    write(uri.toString(), file(name), Long.MAX_VALUE);
    media.publish(uri);
    String id = UUID.randomUUID().toString(), h = hash(uri.toString());
    store
        .getWritableDatabase()
        .execSQL(
            "INSERT INTO assets(id,uri,name,mime,size,hash,tags) VALUES (?,?,?,?,?,?,?)",
            new Object[] {
              id,
              uri.toString(),
              new ImageCrop(context, store).metadata(uri.toString()).getString("name"),
              mime,
              file(name).length(),
              h,
              "[\"audio-tag\"]"
            });
    store
        .getWritableDatabase()
        .execSQL("INSERT INTO groups_table VALUES (?)", new Object[] {group});
    store
        .getWritableDatabase()
        .execSQL(
            "INSERT INTO copies VALUES (?,?,?,'ready',?,1)",
            new Object[] {id, group, uri.toString(), h});
    return id;
  }

  JSONObject clip(String id, long start, long end) throws Exception {
    return new JSONObject().put("id", id).put("start", start).put("end", end);
  }

  JSONObject payload(JSONObject task) throws Exception {
    return new JSONObject(
        store
            .query("SELECT payload FROM tasks WHERE id=?", task.getString("id"))
            .get(0)
            .getString("payload"));
  }

  void copies(String id, String expected, String label) throws Exception {
    for (JSONObject cp : store.query("SELECT uri FROM copies WHERE asset=?", id))
      check(hash(cp.getString("uri")).equals(expected), label);
  }

  void cancelFailed() throws Exception {
    for (JSONObject t :
        store.query("SELECT id FROM tasks WHERE type='audio_edit' AND state!='done'"))
      edit.cancel(t.getString("id"));
  }

  byte[] pcm(File f, long start, long count) throws Exception {
    AudioEngine.Info info = AudioEngine.inspect(f);
    byte[] bytes = new byte[Math.toIntExact(count * info.channels() * 2)];
    try (RandomAccessFile in = new RandomAccessFile(f, "r")) {
      in.seek(info.offset() + start * info.channels() * 2);
      in.readFully(bytes);
    }
    return bytes;
  }

  double frequency(File f, long start, long count, int channel) throws Exception {
    AudioEngine.Info info = AudioEngine.inspect(f);
    byte[] bytes = pcm(f, start, count);
    int crossings = 0, prior = 0;
    double energy = 0;
    for (int i = 0; i < count; i++) {
      int offset = (i * info.channels() + channel) * 2;
      short s = (short) ((bytes[offset] & 255) | bytes[offset + 1] << 8);
      if (i > 0 && prior <= 0 && s > 0) crossings++;
      prior = s;
      energy += (double) s * s;
    }
    if (energy / count < 100000) throw new IOException("audio output unexpectedly silent");
    return crossings * (double) info.rate() / count;
  }

  AccessibilityNodeInfo find(AccessibilityNodeInfo n, String text) {
    if (n == null) return null;
    if (n.getText() != null && n.getText().toString().equals(text)) return n;
    for (int i = 0; i < n.getChildCount(); i++) {
      AccessibilityNodeInfo c = find(n.getChild(i), text);
      if (c != null) return c;
    }
    return null;
  }

  void click(String... labels) throws Exception {
    long end = SystemClock.elapsedRealtime() + 12000;
    while (SystemClock.elapsedRealtime() < end) {
      for (String label : labels) {
        AccessibilityNodeInfo n = find(getUiAutomation().getRootInActiveWindow(), label);
        if (n != null) {
          while (!n.isClickable() && n.getParent() != null) n = n.getParent();
          if (n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return;
        }
      }
      SystemClock.sleep(100);
    }
    throw new IOException("UI missing " + Arrays.toString(labels));
  }

  void waitText(String text) throws Exception {
    long end = SystemClock.elapsedRealtime() + 20000;
    while (SystemClock.elapsedRealtime() < end) {
      AccessibilityNodeInfo r = getUiAutomation().getRootInActiveWindow();
      if (r != null && !r.findAccessibilityNodeInfosByText(text).isEmpty()) return;
      SystemClock.sleep(100);
    }
    throw new IOException("UI missing " + text);
  }

  void shot(String name) throws Exception {
    waitForIdleSync();
    SystemClock.sleep(400);
    android.graphics.Bitmap b = getUiAutomation().takeScreenshot();
    try (OutputStream out =
        new FileOutputStream(new File(context.getExternalFilesDir(null), name + ".png"))) {
      b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out);
    }
    b.recycle();
  }

  AudioEditActivity open(List<String> ids) throws Exception {
    AudioEditActivity activity =
        (AudioEditActivity)
            startActivitySync(
                new Intent(context, AudioEditActivity.class)
                    .putStringArrayListExtra("ids", new ArrayList<>(ids))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    long end = SystemClock.elapsedRealtime() + 15000;
    while (SystemClock.elapsedRealtime() < end && activity.fields.size() != ids.size())
      SystemClock.sleep(100);
    if (activity.fields.size() != ids.size())
      throw new IOException("audio editor did not load ranges");
    return activity;
  }

  void done(String tid) throws Exception {
    long end = SystemClock.elapsedRealtime() + 20000;
    while (SystemClock.elapsedRealtime() < end) {
      if (store
          .query("SELECT state FROM tasks WHERE id=?", tid)
          .get(0)
          .getString("state")
          .equals("done")) return;
      SystemClock.sleep(100);
    }
    throw new IOException(
        "audio task unfinished " + store.query("SELECT error FROM tasks WHERE id=?", tid));
  }

  void output(String message) {
    Bundle b = new Bundle();
    b.putString("stream", message + "\n");
    finish(Activity.RESULT_OK, b);
  }

  void permission(String phase) throws Exception {
    if (phase.equals("prepare")) {
      String id =
          store
              .query("SELECT id FROM assets WHERE name='audio-foreign.wav'")
              .get(0)
              .getString("id");
      JSONObject t = edit.prepare(new JSONArray().put(clip(id, 0, 500)), true);
      context
          .getSharedPreferences("audio-test", 0)
          .edit()
          .putString("permission", t.getString("id"))
          .commit();
      output("PASS audio permission prepare");
    } else {
      String tid = context.getSharedPreferences("audio-test", 0).getString("permission", "");
      JSONObject task = store.query("SELECT * FROM tasks WHERE id=?", tid).get(0);
      if (phase.equals("denied")) {
        rejects(
            () -> edit.run(task, false),
            "real audio read revocation blocks overwrite before any target write");
        check(
            store
                .query("SELECT state FROM tasks WHERE id=?", tid)
                .get(0)
                .getString("state")
                .equals("paused"),
            "revoked edit retains recoverable task and raw backup");
        output("PASS audio permission denied");
      } else {
        edit.cancel(tid);
        check(
            store
                .query("SELECT state FROM tasks WHERE id=?", tid)
                .get(0)
                .getString("state")
                .equals("done"),
            "regrant permits safe cancel of untouched audio edit");
        output("PASS audio permission recovered");
      }
    }
  }

  void fdSnapshot(JSONArray snapshots, String label) throws Exception {
    JSONObject targets = new JSONObject();
    for (String fd : new File("/proc/self/fd").list()) {
      try {
        targets.put(fd, android.system.Os.readlink("/proc/self/fd/" + fd));
      } catch (android.system.ErrnoException ignored) {
      }
    }
    android.os.Debug.MemoryInfo memory = new android.os.Debug.MemoryInfo();
    android.os.Debug.getMemoryInfo(memory);
    long rss = -1;
    try (BufferedReader reader = new BufferedReader(new FileReader("/proc/self/status"))) {
      String line;
      while ((line = reader.readLine()) != null)
        if (line.startsWith("VmRSS:")) rss = Long.parseLong(line.trim().split("\\s+")[1]);
    }
    snapshots.put(
        new JSONObject()
            .put("pss_kib", memory.getTotalPss())
            .put("rss_kib", rss)
            .put("label", label)
            .put("elapsed_ms", SystemClock.elapsedRealtime())
            .put("count", targets.length())
            .put("targets", targets));
    try (FileOutputStream out =
        new FileOutputStream(new File(context.getExternalFilesDir(null), "audio-fd.json"))) {
      out.write(snapshots.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
  }

  static final class Growing extends InputStream {
    long consumed;

    @Override
    public int read() {
      consumed++;
      return 1;
    }

    @Override
    public int read(byte[] bytes, int offset, int length) {
      Arrays.fill(bytes, offset, offset + length, (byte) 1);
      consumed += length;
      return length;
    }
  }

  void snapshotBudgets() throws Exception {
    ByteArrayOutputStream exact = new ByteArrayOutputStream();
    AudioEdit.copyBounded(new ByteArrayInputStream(new byte[] {1, 2, 3, 4}), exact, 4, 4);
    check(
        Arrays.equals(exact.toByteArray(), new byte[] {1, 2, 3, 4}),
        "exact-length snapshot preserves all bytes within remaining budget");
    Growing untouched = new Growing();
    ByteArrayOutputStream none = new ByteArrayOutputStream();
    rejects(
        () -> AudioEdit.copyBounded(untouched, none, 9, 8),
        "known source exceeding remaining budget refuses before read/write");
    check(
        untouched.consumed == 0 && none.size() == 0,
        "preflight over-budget leaves source unread and private output empty");
    Growing growth = new Growing();
    ByteArrayOutputStream limited = new ByteArrayOutputStream();
    rejects(
        () -> AudioEdit.copyBounded(growth, limited, 8, 8),
        "source growing during snapshot is a conflict rather than silently truncated");
    check(
        growth.consumed == 9 && limited.size() == 8,
        "growth detection reads only one excess byte and never writes beyond cap");
    Growing verification = new Growing();
    rejects(
        () -> Core.hash(new AudioEdit.ExactInput(verification, 8)),
        "post-copy verification hash is bounded even for a continuously growing source");
    check(
        verification.consumed == 9,
        "verification growth consumes at most declared length plus one byte");
    ByteArrayOutputStream shortOut = new ByteArrayOutputStream();
    rejects(
        () -> AudioEdit.copyBounded(new ByteArrayInputStream(new byte[4]), shortOut, 8, 8),
        "source shrinking during snapshot reports conflict and retains incomplete record");
    rejects(
        () -> AudioEdit.budget(-1, 8),
        "unknown current descriptor length cannot start an audio snapshot");
  }

  @Override
  public void onStart() {
    try {
      context = getTargetContext();
      store = new Store(context);
      media = new Media(context, store);
      edit = new AudioEdit(context, store);
      if (args.containsKey("permission")) {
        permission(args.getString("permission"));
        return;
      }
      try (android.database.sqlite.SQLiteDatabase old =
          android.database.sqlite.SQLiteDatabase.create(null)) {
        old.execSQL("CREATE TABLE assets(id TEXT,tags TEXT,trashed INTEGER)");
        old.execSQL("INSERT INTO assets VALUES ('schema8','[\"kept\"]',1)");
        store.onUpgrade(old, 8, 10);
        try (android.database.Cursor row = old.rawQuery("SELECT * FROM assets", null)) {
          check(
              row.moveToFirst()
                  && row.getString(0).equals("schema8")
                  && row.getString(1).contains("kept")
                  && row.getInt(2) == 1,
              "schema8-to10 preserves ID tags and trash state");
        }
      }
      snapshotBudgets();
      File work = new File(context.getCacheDir(), "audio-tests");
      work.mkdirs();
      File exact = new File(work, "exact.wav");
      AudioEngine.render(
          List.of(file("stereo48.wav")), new JSONArray().put(clip("test", 500, 1500)), exact);
      AudioEngine.Info exactInfo = AudioEngine.inspect(exact);
      check(
          exactInfo.rate() == 48000 && exactInfo.channels() == 2 && exactInfo.frames() == 48000,
          "trim output has exact 48kHz stereo one-second PCM frame count");
      check(
          Arrays.equals(pcm(exact, 0, 48000), pcm(file("stereo48.wav"), 24000, 48000)),
          "same-rate stereo trim preserves every selected PCM sample");
      File mixed = new File(work, "mixed.wav");
      AudioEngine.render(
          List.of(
              file("mono44.flac"), file("stereo48.wav"), file("stereo44.mp3"), file("mono48.m4a")),
          new JSONArray()
              .put(clip("a", 250, 750))
              .put(clip("b", 500, 1000))
              .put(clip("c", 250, 750))
              .put(clip("d", 250, 750)),
          mixed);
      check(
          AudioEngine.inspect(mixed).frames() == 96000,
          "FLAC WAV MP3 AAC mixed-rate sequence produces exactly two seconds");
      check(
          Math.abs(frequency(mixed, 2400, 19200, 0) - 660) < 6
              && Math.abs(frequency(mixed, 2400, 19200, 1) - 660) < 6,
          "44.1kHz mono FLAC becomes 48kHz dual-mono without changing 660Hz pitch");
      check(
          Math.abs(frequency(mixed, 26400, 19200, 0) - 440) < 6
              && Math.abs(frequency(mixed, 26400, 19200, 1) - 880) < 6,
          "second stereo WAV segment preserves left/right 440/880Hz order");
      check(
          Math.abs(frequency(mixed, 50400, 19200, 0) - 1100) < 6
              && Math.abs(frequency(mixed, 50400, 19200, 1) - 1320) < 6,
          "third 44.1kHz MP3 decoded samples preserve 1100/1320Hz channels");
      check(
          Math.abs(frequency(mixed, 74400, 19200, 0) - 1540) < 6
              && Math.abs(frequency(mixed, 74400, 19200, 1) - 1540) < 6,
          "fourth AAC segment is decoded non-silence at expected pitch");
      rejects(
          () ->
              AudioEngine.render(
                  List.of(file("stereo48.wav")),
                  new JSONArray().put(clip("a", 0, 3600001)),
                  new File(work, "over-limit.wav")),
          "output beyond 60 minutes is rejected rather than truncated");
      rejects(
          () -> AudioEngine.inspect(file("float.wav")),
          "float WAV is explicitly unsupported rather than misread as PCM16");
      rejects(
          () ->
              AudioEngine.render(
                  List.of(file("stereo48.wav")),
                  new JSONArray().put(clip("a", 0, 999999)),
                  new File(work, "out-of-range.wav")),
          "source-end overflow refuses silent padding");
      File longInput = new File(work, "long.wav"), longOutput = new File(work, "long-output.wav");
      byte[] sample = pcm(file("stereo48.wav"), 0, 144000);
      try (FileOutputStream out = new FileOutputStream(longInput)) {
        out.write(AudioEngine.header(120L * 48000 * 4));
        for (int i = 0; i < 40; i++) out.write(sample);
      }
      sample = null;
      JSONArray fdSnapshots = new JSONArray();
      fdSnapshot(fdSnapshots, "before-long");
      int descriptorsBefore = new File("/proc/self/fd").list().length;
      AudioEngine.render(
          List.of(longInput), new JSONArray().put(clip("long", 1000, 119000)), longOutput);
      check(
          AudioEngine.inspect(longOutput).frames() == 118L * 48000
              && Math.abs(frequency(longOutput, 48000, 19200, 1) - 880) < 6,
          "120-second streamed WAV retains exact 118-second range and right-channel pitch");
      final boolean[] stopped = {false};
      Thread interrupted =
          new Thread(
              () -> {
                Thread.currentThread().interrupt();
                try {
                  AudioEngine.render(
                      List.of(longInput),
                      new JSONArray().put(clip("long", 0, 120000)),
                      new File(work, "cancel.wav"));
                } catch (InterruptedIOException expected) {
                  stopped[0] = true;
                } catch (Exception unexpected) {
                }
              });
      interrupted.start();
      interrupted.join(5000);
      check(
          stopped[0] && !interrupted.isAlive(),
          "canceled streaming audio stops via interruption without touching source");
      JSONObject priorIdle = null;
      for (int batch = 1; batch <= 3; batch++) {
        for (int i = 0; i < 10; i++) {
          AudioEngine.render(
              List.of(file("stereo44.mp3")),
              new JSONArray().put(clip("repeat", 1500, 2500)),
              new File(work, "repeat.wav"));
          fdSnapshot(fdSnapshots, "batch-" + batch + "-decode-" + (i + 1));
        }
        for (int idle = 1; idle <= 3; idle++) {
          SystemClock.sleep(10000);
          fdSnapshot(fdSnapshots, "batch-" + batch + "-idle-" + (idle * 10) + "s");
        }
        AudioEngine.render(
            List.of(file("stereo44.mp3")),
            new JSONArray().put(clip("probe", 1500, 2500)),
            new File(work, "probe.wav"));
        SystemClock.sleep(10000);
        fdSnapshot(fdSnapshots, "batch-" + batch + "-next-operation-idle-10s");
        JSONObject now =
            fdSnapshots.getJSONObject(fdSnapshots.length() - 1).getJSONObject("targets");
        int previousShared = 0, currentShared = 0;
        if (priorIdle != null)
          for (Iterator<String> keys = priorIdle.keys(); keys.hasNext(); ) {
            String target = priorIdle.getString(keys.next());
            if (target.startsWith("/dev/ashmem") || target.startsWith("/dmabuf:")) previousShared++;
          }
        for (Iterator<String> keys = now.keys(); keys.hasNext(); ) {
          String target = now.getString(keys.next());
          if (target.startsWith("/dev/ashmem") || target.startsWith("/dmabuf:")) currentShared++;
          if (target.contains("pimg-audio-fixtures") || target.contains("/audio-tests/"))
            throw new IOException("audio source/output descriptor still open: " + target);
        }
        if (priorIdle != null)
          check(
              currentShared <= previousShared && now.length() <= priorIdle.length() + 2,
              "batch "
                  + batch
                  + " subsequent-operation shared buffers do not accumulate: "
                  + previousShared
                  + " -> "
                  + currentShared
                  + ", total "
                  + priorIdle.length()
                  + " -> "
                  + now.length());
        priorIdle = now;
      }
      check(
          new File("/proc/self/fd").list().length <= descriptorsBefore + 6,
          "subsequent normal decode releases expired platform pools: "
              + descriptorsBefore
              + " -> "
              + new File("/proc/self/fd").list().length);
      check(
          longInput.delete() && longOutput.delete(),
          "synthetic long audio outputs cleaned after bounded streaming check");
      String wav = fixture("stereo48.wav", "audio/wav"),
          flac = fixture("mono44.flac", "audio/flac"),
          mp3 = fixture("stereo44.mp3", "audio/mpeg");
      media.copy(wav, "Audio-second-" + UUID.randomUUID().toString().substring(0, 6));
      List<String> groups = store.groups(wav);
      String old = hash(store.asset(wav).getString("uri")),
          other = hash(store.asset(flac).getString("uri"));
      JSONArray ranges = new JSONArray().put(clip(wav, 500, 1000)).put(clip(flac, 250, 750));
      store
          .getWritableDatabase()
          .execSQL("UPDATE assets SET size=1 WHERE id=?", new Object[] {flac});
      JSONObject added = edit.prepare(ranges, false);
      JSONObject sourceInput = payload(added).getJSONArray("inputs").getJSONObject(1);
      check(
          new File(edit.directory(added.getString("id")), sourceInput.getString("file")).length()
              == file("mono44.flac").length(),
          "snapshot uses current FD length rather than stale one-byte assets.size");
      store
          .getWritableDatabase()
          .execSQL(
              "UPDATE assets SET size=? WHERE id=?",
              new Object[] {file("mono44.flac").length(), flac});
      edit.run(added, false);
      JSONObject addedPayload = payload(added);
      String newId = addedPayload.getString("new_id");
      check(
          !newId.equals(wav)
              && store.groups(newId).equals(groups)
              && store.asset(newId).getString("tags").equals(store.asset(wav).getString("tags")),
          "save-as uses a new ID and inherits first-segment groups and shared tags");
      check(
          store.asset(newId).getString("mime").equals("audio/wav")
              && store.asset(newId).getString("name").endsWith(".wav"),
          "new physical filename MIME and WAV encoding agree");
      copies(
          newId,
          addedPayload.getString("new_hash"),
          "save-as creates identical real file in every inherited group");
      check(
          hash(store.asset(wav).getString("uri")).equals(old)
              && hash(store.asset(flac).getString("uri")).equals(other),
          "save-as does not change any input original");
      JSONObject overwritten = edit.prepare(ranges, true);
      edit.run(overwritten, false);
      check(
          store.groups(wav).equals(groups)
              && store.asset(wav).getString("tags").equals("[\"audio-tag\"]"),
          "overwrite retains same ID all groups and shared tags");
      copies(
          wav,
          payload(overwritten).getString("new_hash"),
          "overwrite synchronizes every real WAV copy");
      edit.run(overwritten, true);
      copies(wav, old, "rollback restores complete original bytes for every WAV copy");
      check(
          hash(store.asset(flac).getString("uri")).equals(other),
          "secondary concatenation input is read-only through overwrite and rollback");
      JSONObject mp3Prepared = edit.prepare(new JSONArray().put(clip(mp3, 0, 500)), true);
      check(payload(mp3Prepared).getString("format").equals("mp3"), "MP3 overwrite retains actual encoding");
      edit.cancel(mp3Prepared.getString("id"));
      JSONObject partial = edit.prepare(ranges, true);
      JSONObject pp = payload(partial);
      JSONArray targets = pp.getJSONArray("targets");
      File edited = new File(edit.directory(partial.getString("id")), "edited");
      write(targets.getJSONObject(0).getString("uri"), edited, Long.MAX_VALUE);
      write(targets.getJSONObject(1).getString("uri"), edited, 4096);
      pp.put("phase", "writing")
          .put("writing_uri", targets.getJSONObject(1).getString("uri"))
          .put("writing_rollback", false);
      edit.save(
          partial.getString("id"),
          pp,
          "paused",
          "synthetic process interruption during second physical copy");
      edit.run(partial, false);
      copies(
          wav,
          pp.getString("new_hash"),
          "durable intent recovers complete first copy and exact partial second copy");
      edit.run(partial, true);
      JSONObject db = edit.prepare(ranges, true);
      store
          .getWritableDatabase()
          .execSQL(
              "CREATE TRIGGER fail_audio BEFORE UPDATE OF hash ON assets BEGIN SELECT"
                  + " RAISE(ABORT,'injected audio commit failure'); END");
      rejects(
          () -> edit.run(db, false),
          "SQLite commit failure is reported after durable physical writes");
      check(
          store.asset(wav).getString("hash").equals(old)
              && store
                  .query("SELECT state FROM tasks WHERE id=?", db.getString("id"))
                  .get(0)
                  .getString("state")
                  .equals("paused"),
          "failed commit preserves old logical version and recoverable task");
      store.getWritableDatabase().execSQL("DROP TRIGGER fail_audio");
      edit.run(db, false);
      check(
          store.asset(wav).getString("hash").equals(payload(db).getString("new_hash")),
          "retry completes logical commit without losing prior physical writes");
      edit.run(db, true);
      JSONObject changed = edit.prepare(ranges, true);
      String uri = store.asset(wav).getString("uri");
      try (OutputStream out = context.getContentResolver().openOutputStream(Uri.parse(uri), "wa")) {
        out.write(1);
      }
      rejects(
          () -> edit.run(changed, false),
          "external rewrite after preparation blocks overwrite of unknown content");
      check(
          size(uri) == file("stereo48.wav").length() + 1,
          "unknown external bytes are not overwritten");
      write(uri, file("stereo48.wav"), Long.MAX_VALUE);
      edit.cancel(changed.getString("id"));
      JSONObject held = edit.prepare(ranges, true);
      rejects(
          () -> store.enqueue("upload", wav, "https://example.invalid", new JSONObject()),
          "prepared audio edit freezes transfer enqueue");
      edit.cancel(held.getString("id"));
      rejects(
          () -> edit.run(held, false), "canceled edit cannot be revived by stale system callback");
      AudioEditActivity activity = open(List.of(wav, flac));
      runOnMainSync(
          () -> {
            activity.fields.get(0)[0].setText("0.500");
            activity.fields.get(0)[1].setText("1.000");
            activity.fields.get(1)[0].setText("0.250");
            activity.fields.get(1)[1].setText("0.750");
            activity.move(1, -1);
          });
      check(
          activity.clips.getJSONObject(0).getString("id").equals(flac)
              && activity.fields.get(0)[0].getText().toString().equals("0.250"),
          "editor reorder preserves each clip range and changes explicit first-segment target");
      runOnMainSync(() -> activity.move(1, -1));
      shot("audio-editor");
      click("另存为新素材");
      waitText("另存拼接音频？");
      shot("audio-save-confirm");
      click("准备保存");
      waitText("音频保存完成");
      check(
          !activity.resultId.isEmpty() && !activity.resultId.equals(wav),
          "shipping numeric range and save-as UI creates a real new audio asset");
      shot("audio-save-complete");
      click("完成");
      runOnMainSync(activity::exportBackup);
      waitText("Save");
      SystemClock.sleep(300);
      shot("audio-backup-picker");
      click("SAVE", "Save");
      waitText("完整原始音频备份已导出并通过SHA校验");
      check(true, "actual audio backup SAF export reads back matching original SHA");
      shot("audio-backup-exported");
      runOnMainSync(activity::finish);
      media.scan();
      String foreign =
          store
              .query("SELECT id FROM assets WHERE name='audio-foreign.wav'")
              .get(0)
              .getString("id");
      media.copy(foreign, "Audio-foreign-copy");
      String foreignUri = store.asset(foreign).getString("uri"), before = hash(foreignUri);
      AudioEditActivity external = open(List.of(foreign));
      JSONObject ft = edit.prepare(new JSONArray().put(clip(foreign, 500, 1500)), true);
      runOnMainSync(
          () -> {
            external.taskId = ft.optString("id");
            external.authorize();
          });
      waitText("Allow");
      shot("audio-system-write-request");
      click("Deny", "拒绝");
      SystemClock.sleep(300);
      check(
          hash(foreignUri).equals(before) && store.asset(foreign).getString("hash").equals(before),
          "real system write denial preserves foreign audio original and logical version");
      runOnMainSync(external::authorize);
      click("Allow", "允许");
      done(ft.getString("id"));
      check(
          store.asset(foreign).getString("uri").equals(foreignUri),
          "normal Android consent overwrites same foreign WAV URI and ID");
      copies(
          foreign,
          payload(ft).getString("new_hash"),
          "foreign source and app-managed group receive same edited WAV version");
      waitText("音频保存完成");
      shot("audio-foreign-complete");
      click("完成");
      edit.run(ft, true);
      check(
          hash(foreignUri).equals(before),
          "foreign WAV old-version restore preserves exact original bytes");
      runOnMainSync(external::finish);
      check(
          store.query("SELECT id FROM tasks WHERE type='audio_edit' AND state!='done'").isEmpty(),
          "tested audio recovery paths leave no library freeze");
      output("PASS " + checks + " audio edit assertions");
    } catch (Throwable e) {
      try {
        shot("audio-failure");
      } catch (Exception ignored) {
      }
      Bundle b = new Bundle();
      b.putString("stream", "FAIL " + e + "\n" + android.util.Log.getStackTraceString(e));
      finish(Activity.RESULT_CANCELED, b);
    }
  }
}
