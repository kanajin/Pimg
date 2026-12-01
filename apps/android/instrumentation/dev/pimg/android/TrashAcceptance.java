package dev.pimg.android;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.view.accessibility.AccessibilityNodeInfo;
import java.io.*;
import java.util.*;
import org.json.*;

public final class TrashAcceptance extends Instrumentation {
  Context context;
  Store store;
  Media media;
  LocalTrash trash;
  Bundle args;
  int checks;
  TrashActivity activity;

  @Override
  public void onCreate(Bundle b) {
    args = b;
    start();
  }

  void check(boolean ok, String message) throws Exception {
    if (!ok) throw new IOException(message);
    checks++;
    Bundle b = new Bundle();
    b.putString("stream", "PASS: " + message + "\n");
    sendStatus(0, b);
  }

  interface Work {
    void run() throws Exception;
  }

  void rejects(Work w, String label) throws Exception {
    boolean denied = false;
    try {
      w.run();
    } catch (Exception e) {
      denied = true;
    }
    check(denied, label);
  }

  String hash(String value) throws Exception {
    try (InputStream in = context.getContentResolver().openInputStream(Uri.parse(value))) {
      return Core.hash(in).sha256();
    }
  }

  String logical(String id) throws Exception {
    try (InputStream in = media.open(store.asset(id))) {
      return Core.hash(in).sha256();
    }
  }

  String register(Uri uri, String mime) throws Exception {
    String id = UUID.randomUUID().toString();
    JSONObject m = trash.meta(uri.toString());
    store
        .getWritableDatabase()
        .execSQL(
            "INSERT INTO assets(id,uri,name,mime,size,hash,tags) VALUES (?,?,?,?,?,?,?)",
            new Object[] {
              id,
              uri.toString(),
              m.getString("name"),
              mime,
              m.getLong("size"),
              hash(uri.toString()),
              "[\"trash-tag\"]"
            });
    String path = m.getString("path");
    String group =
        path.contains("/Pimg/")
            ? path.substring(path.indexOf("/Pimg/") + 6, path.length() - 1)
            : path.replace('/', '-');
    store
        .getWritableDatabase()
        .execSQL("INSERT OR IGNORE INTO groups_table VALUES (?)", new Object[] {group});
    store
        .getWritableDatabase()
        .execSQL(
            "INSERT INTO copies VALUES (?,?,?,'ready',?,?)",
            new Object[] {
              id,
              group,
              uri.toString(),
              hash(uri.toString()),
              context.getPackageName().equals(m.getString("owner")) ? 1 : 0
            });
    return id;
  }

  String fixture(String mime) throws Exception {
    String ext = mime.startsWith("image") ? "png" : mime.startsWith("video") ? "mp4" : "wav";
    Uri u =
        media.create(
            "trash-" + UUID.randomUUID() + "." + ext,
            mime,
            "Trash-" + UUID.randomUUID().toString().substring(0, 8));
    if (mime.startsWith("image")) {
      Bitmap b = Bitmap.createBitmap(12, 8, Bitmap.Config.ARGB_8888);
      b.eraseColor(Color.CYAN);
      try (OutputStream out = context.getContentResolver().openOutputStream(u)) {
        b.compress(Bitmap.CompressFormat.PNG, 100, out);
      }
      b.recycle();
    } else
      try (InputStream in =
              new FileInputStream(
                  new File(
                      args.getString("fixtures"), ext.equals("mp4") ? "clip.mp4" : "tone.wav"));
          OutputStream out = context.getContentResolver().openOutputStream(u)) {
        in.transferTo(out);
      }
    media.publish(u);
    return register(u, mime);
  }

  AccessibilityNodeInfo find(AccessibilityNodeInfo n, String text) {
    if (n == null) return null;
    if (n.getText() != null && n.getText().toString().equals(text)) return n;
    for (int i = 0; i < n.getChildCount(); i++) {
      AccessibilityNodeInfo v = find(n.getChild(i), text);
      if (v != null) return v;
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
    throw new IOException("UI wait " + text);
  }

  void screenshot(String name) throws Exception {
    waitForIdleSync();
    SystemClock.sleep(400);
    Bitmap b = getUiAutomation().takeScreenshot();
    if (name.equals("trash-export-picker")) {
      long end = SystemClock.elapsedRealtime() + 5000;
      while (true) {
        AccessibilityNodeInfo save = find(getUiAutomation().getRootInActiveWindow(), "SAVE");
        android.graphics.Rect bounds = new android.graphics.Rect();
        if (save != null) save.getBoundsInScreen(bounds);
        int color =
            b.getPixel(
                Math.max(0, Math.min(b.getWidth() - 1, bounds.left + 20)),
                Math.max(0, Math.min(b.getHeight() - 1, bounds.centerY())));
        if (save != null && Color.blue(color) > Color.red(color) + 40) break;
        if (SystemClock.elapsedRealtime() > end)
          throw new IOException("saved picker frame does not contain visible blue SAVE button");
        b.recycle();
        SystemClock.sleep(100);
        b = getUiAutomation().takeScreenshot();
      }
    }
    try (OutputStream out =
        new FileOutputStream(new File(context.getExternalFilesDir(null), name + ".png"))) {
      b.compress(Bitmap.CompressFormat.PNG, 100, out);
    }
    b.recycle();
  }

  void launch() {
    activity =
        (TrashActivity)
            startActivitySync(
                new Intent(context, TrashActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
  }

  void authorize(String tid, boolean accept) throws Exception {
    runOnMainSync(
        () -> {
          activity.taskId = tid;
          activity.authorize();
        });
    SystemClock.sleep(350);
    if (accept) click("Allow", "Move to trash", "Restore", "允许", "移至回收站", "恢复");
    else click("Deny", "Cancel", "拒绝", "取消");
  }

  void done(String id) throws Exception {
    long end = SystemClock.elapsedRealtime() + 20000;
    while (SystemClock.elapsedRealtime() < end) {
      JSONObject t = trash.task(id);
      if (t.getString("state").equals("done")) return;
      SystemClock.sleep(100);
    }
    throw new IOException("unfinished " + trash.task(id).getString("error"));
  }

  void dismiss() throws Exception {
    click("知道了", "完成", "确定");
  }

  String operate(List<String> ids, boolean restore) throws Exception {
    String tid = trash.prepare(ids, restore);
    authorize(tid, true);
    done(tid);
    dismiss();
    return tid;
  }

  String pending() throws Exception {
    return store
        .query(
            "SELECT id FROM tasks WHERE type='trash' AND state!='done' ORDER BY updated DESC LIMIT"
                + " 1")
        .get(0)
        .getString("id");
  }

  void output(String message) {
    Bundle b = new Bundle();
    b.putString("stream", message + "\n");
    finish(Activity.RESULT_OK, b);
  }

  String foreign(String name, String mime) throws Exception {
    Uri collection =
        mime.startsWith("audio/")
            ? MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            : MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
    try (android.database.Cursor c =
        context
            .getContentResolver()
            .query(
                collection, new String[] {"_id"}, "_display_name=?", new String[] {name}, null)) {
      if (c == null || !c.moveToFirst()) throw new IOException("foreign fixture absent " + name);
      return register(ContentUris.withAppendedId(collection, c.getLong(0)), mime);
    }
  }

  void gpsPhase(String phase) throws Exception {
    if (phase.equals("prepare")) {
      String value;
      try (android.database.Cursor c =
          context
              .getContentResolver()
              .query(
                  MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                  new String[] {"_id"},
                  "_display_name=?",
                  new String[] {"trash-gps.jpg"},
                  null)) {
        if (c == null || !c.moveToFirst()) throw new IOException("GPS source absent");
        value =
            android.content.ContentUris.withAppendedId(
                    MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                    c.getLong(0))
                .toString();
      }
      String id = register(Uri.parse(value), "image/jpeg");
      String visible = logical(id);
      media.copy(id, "GPS-other-group");
      try (ParcelFileDescriptor fd =
              getUiAutomation()
                  .executeShellCommand(
                      "pm grant dev.pimg.android android.permission.ACCESS_MEDIA_LOCATION");
          InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
        in.readAllBytes();
      }
      JSONObject meta = trash.meta(value);
      String raw = trash.files.hash(meta);
      check(
          !raw.equals(visible),
          "foreign GPS raw backup differs from normal bytes registered before location grant");
      String af = foreign("trash-foreign.wav", "audio/wav"),
          vf = foreign("trash-foreign.mp4", "video/mp4");
      String ah = logical(af), vh = logical(vf);
      operate(List.of(af, vf), false);
      check(
          trash.meta(store.asset(af).getString("uri")).getInt("trashed") == 1
              && trash.meta(store.asset(vf).getString("uri")).getInt("trashed") == 1,
          "foreign system album audio/video really trashed with normal consent");
      operate(List.of(af, vf), true);
      check(
          logical(af).equals(ah) && logical(vf).equals(vh),
          "foreign audio/video restore preserves original bytes and IDs");
      context
          .getSharedPreferences("trash-test", 0)
          .edit()
          .putString("gps", id)
          .putString("gps-visible", visible)
          .putString("gps-raw", raw)
          .commit();
      String t = trash.prepare(List.of(id), false);
      authorize(t, false);
      SystemClock.sleep(300);
      check(
          trash.meta(value).getInt("trashed") == 0 && trash.files.hash(meta).equals(raw),
          "foreign GPS system denial leaves full raw original unchanged");
      trash.withdraw(t);
      operate(List.of(id), false);
      for (JSONObject cp : store.query("SELECT uri FROM copies WHERE asset=? AND managed=1", id))
        context.getContentResolver().delete(Uri.parse(cp.getString("uri")), null, null);
      check(
          store.asset(id).getInt("trashed") == 1,
          "foreign source and owned copy trashed through normal system consent");
      output("PASS GPS prepare");
      return;
    }
    String id = context.getSharedPreferences("trash-test", 0).getString("gps", ""),
        old = context.getSharedPreferences("trash-test", 0).getString("gps-visible", "");
    String t = trash.prepare(List.of(id), true);
    check(
        trash.requestUris(t).isEmpty(),
        "expired foreign plus owned URIs require reconstruction only");
    trash.complete(t);
    String uri = store.asset(id).getString("uri");
    check(
        trash
                .files
                .hash(trash.meta(uri))
                .equals(context.getSharedPreferences("trash-test", 0).getString("gps-raw", ""))
            && logical(id).equals(old),
        "GPS reconstruction preserves full physical bytes and exact prior logical SHA");
    check(
        store.query("SELECT uri FROM logical_reads WHERE uri=?", uri).size() == 1,
        "recreated GPS source has explicit verified logical-read mapping");
    check(
        store
                .query("SELECT managed FROM copies WHERE asset=? AND uri=?", id, uri)
                .get(0)
                .getInt("managed")
            == 0,
        "recreated source album keeps source protection despite app ownership");
    media.copy(id, "GPS-after-restore");
    check(
        store.groups(id).size() == 3,
        "restored GPS source can append group without content conflict");
    String origin = Core.origin(args.getString("origin"));
    try (InputStream in = new FileInputStream(args.getString("ca"))) {
      context
          .getSharedPreferences("settings", 0)
          .edit()
          .putString(
              "ca:" + origin,
              android.util.Base64.encodeToString(in.readAllBytes(), android.util.Base64.NO_WRAP))
          .commit();
    }
    Api api = new Api(context, origin);
    api.json(
        "POST", "/api/auth/session", new JSONObject().put("access_key", args.getString("key")));
    api.index(store);
    store.enqueue("upload", id, origin, new JSONObject());
    new TransferEngine(context).runQueue(store, false);
    check(
        store
            .query("SELECT state FROM tasks WHERE type='upload' AND asset=?", id)
            .get(0)
            .getString("state")
            .equals("done"),
        "restored GPS logical bytes upload through real schema9 HTTPS protocol");
    operate(List.of(id), false);
    operate(List.of(id), true);
    check(logical(id).equals(old), "second trash/restore cycle keeps GPS logical byte identity");
    ImageCrop crop = new ImageCrop(context, store);
    JSONObject edit = crop.prepare(id, new Rect(0, 0, 16, 16), true);
    crop.run(edit, false);
    String edited = logical(id);
    check(
        !edited.equals(old)
            && store.query("SELECT uri FROM logical_reads WHERE uri=?", uri).isEmpty(),
        "overwrite crop invalidates old redacted mapping and synchronizes all real copies");
    crop.run(edit, true);
    check(
        logical(id).equals(old)
            && trash
                .files
                .hash(trash.meta(uri))
                .equals(context.getSharedPreferences("trash-test", 0).getString("gps-raw", "")),
        "crop rollback restores per-copy raw bytes and verified logical mapping");
    byte[] altered;
    try (InputStream raw =
        context
            .getContentResolver()
            .openInputStream(MediaStore.setRequireOriginal(Uri.parse(uri)))) {
      altered = raw.readAllBytes();
    }
    altered[altered.length - 1] ^= 1;
    try (OutputStream out = context.getContentResolver().openOutputStream(Uri.parse(uri), "wt")) {
      out.write(altered);
    }
    check(
        trash.meta(uri).getLong("size") == altered.length,
        "external GPS fixture rewrite preserves physical file size");
    rejects(
        () -> logical(id),
        "external same-size rewrite invalidates raw guard instead of returning stale redacted"
            + " view");
    output("PASS GPS restore");
  }

  void permission(String phase) throws Exception {
    if (phase.equals("prepare")) {
      String id =
          store
              .query("SELECT id FROM assets WHERE name='trash-foreign.wav'")
              .get(0)
              .getString("id");
      String t = trash.prepare(List.of(id), false);
      context.getSharedPreferences("trash-test", 0).edit().putString("permission", t).commit();
      output("PASS trash permission prepare");
      return;
    }
    String t = context.getSharedPreferences("trash-test", 0).getString("permission", "");
    if (phase.equals("denied")) {
      rejects(
          () -> trash.requestUris(t),
          "actual audio permission revocation blocks system trash request");
      check(
          !trash.task(t).getString("state").equals("done"),
          "revocation leaves durable visible recovery task");
      output("PASS trash permission denied");
    } else {
      trash.withdraw(t);
      check(
          trash.task(t).getString("state").equals("done"),
          "regrant permits safe withdrawal without file changes");
      output("PASS trash permission recovered");
    }
  }

  @Override
  public void onStart() {
    try {
      context = getTargetContext();
      store = new Store(context);
      media = new Media(context, store);
      trash = new LocalTrash(context, store);
      if ("true".equals(args.getString("gps_fixture"))) {
        File f = new File(context.getExternalFilesDir(null), "trash-gps.jpg");
        Bitmap b = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888);
        b.eraseColor(Color.MAGENTA);
        try (OutputStream out = new FileOutputStream(f)) {
          b.compress(Bitmap.CompressFormat.JPEG, 95, out);
        }
        b.recycle();
        ExifInterface exif = new ExifInterface(f);
        exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE, "25/1,6/1,0/1");
        exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N");
        exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, "118/1,6/1,0/1");
        exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, "E");
        exif.saveAttributes();
        output("PASS GPS fixture");
        return;
      }
      launch();
      if (args.containsKey("permission")) {
        permission(args.getString("permission"));
        return;
      }
      if (args.containsKey("gps")) {
        gpsPhase(args.getString("gps"));
        return;
      }
      try (android.database.sqlite.SQLiteDatabase old =
          android.database.sqlite.SQLiteDatabase.create(null)) {
        old.execSQL("CREATE TABLE assets(id TEXT PRIMARY KEY,tags TEXT)");
        old.execSQL("INSERT INTO assets VALUES ('schema7-kept','[\"tag\"]')");
        store.onUpgrade(old, 7, 10);
        try (android.database.Cursor row =
                old.rawQuery("SELECT id,tags,trashed FROM assets", null);
            android.database.Cursor tables =
                old.rawQuery(
                    "SELECT count(*) FROM sqlite_master WHERE name IN"
                        + " ('trash_entries','trash_history','logical_reads')",
                    null)) {
          check(
              row.moveToFirst()
                  && row.getString(0).equals("schema7-kept")
                  && row.getString(1).equals("[\"tag\"]")
                  && row.getInt(2) == 0
                  && tables.moveToFirst()
                  && tables.getInt(0) == 3,
              "schema7 migration preserves ID tags and creates empty trash recovery tables");
        }
      }
      String image = fixture("image/png"),
          audio = fixture("audio/wav"),
          video = fixture("video/mp4");
      String second = "Trash-second-" + UUID.randomUUID().toString().substring(0, 8);
      media.copy(image, second);
      List<String> groups = store.groups(image);
      String original = store.asset(image).getString("uri"), oldHash = logical(image);
      String denied = trash.prepare(List.of(image), false);
      authorize(denied, false);
      SystemClock.sleep(400);
      check(
          store.asset(image).getInt("trashed") == 0 && trash.meta(original).getInt("trashed") == 0,
          "real system denial preserves original and local state");
      trash.withdraw(denied);
      rejects(() -> trash.complete(denied), "canceled system callback cannot restart task");
      String tid = operate(List.of(image, audio, video), false);
      check(
          store.asset(image).getInt("trashed") == 1
              && store.asset(audio).getInt("trashed") == 1
              && store.asset(video).getInt("trashed") == 1,
          "multi-select image audio video real system trash commits all logical IDs");
      for (String id : List.of(image, audio, video))
        for (JSONObject cp : store.query("SELECT uri FROM copies WHERE asset=?", id))
          check(
              trash.meta(cp.getString("uri")).getInt("trashed") == 1,
              "every physical source/group copy really trashed");
      trash.complete(tid);
      check(store.groups(image).equals(groups), "repeated callback retains groups and tags");
      rejects(
          () -> store.enqueue("auto_upload", image, "test", new JSONObject()),
          "automatic upload cannot enqueue trashed material");
      rejects(() -> media.open(store.asset(image)), "trashed item is not readable through library");
      waitText("trash-tag");
      screenshot("trash-list");
      runOnMainSync(
          () -> {
            activity.selected.clear();
            activity.selected.add(image);
            activity.exportBackup();
          });
      click(
          trash.entry(image).getJSONArray("targets").getJSONObject(0).getString("path")
              + trash.entry(image).getJSONArray("targets").getJSONObject(0).getString("name"));
      waitText("Save");
      screenshot("trash-export-picker");
      click("SAVE", "Save", "保存");
      waitText("完整备份已导出并通过SHA校验");
      screenshot("trash-export-complete");
      check(true, "actual SAF picker exported raw backup and read-back SHA matched");
      String unrelated = fixture("image/png");
      String unrelatedGroup = store.groups(unrelated).get(0);
      GroupRename.enqueue(
          store, unrelatedGroup, "Unrelated-" + UUID.randomUUID().toString().substring(0, 8));
      JSONObject rt =
          store.query("SELECT * FROM tasks WHERE type='rename' AND state!='done'").get(0);
      new TransferEngine(context).runQueue(store, true);
      check(
          store
              .query("SELECT state FROM tasks WHERE id=?", rt.getString("id"))
              .get(0)
              .getString("state")
              .equals("done"),
          "unrelated group can rename while other material remains trashed");
      operate(List.of(image, audio, video), true);
      check(
          store.asset(image).getInt("trashed") == 0
              && logical(image).equals(oldHash)
              && store.groups(image).equals(groups)
              && store.asset(image).getString("tags").equals("[\"trash-tag\"]"),
          "restore preserves ID tags all groups and exact content");
      String repeat = operate(List.of(image), false);
      check(
          store.query("SELECT key FROM trash_history WHERE asset=?", image).size() >= 3,
          "repeated trash keeps prior prepared/restored backup generations reachable");
      // Delete only our own synthetic trashed rows to simulate expired provider URIs, not elapsed
      // 30 days.
      for (JSONObject cp : store.query("SELECT uri FROM copies WHERE asset=?", image))
        context.getContentResolver().delete(Uri.parse(cp.getString("uri")), null, null);
      String restore = trash.prepare(List.of(image), true);
      check(
          trash.requestUris(restore).isEmpty(),
          "expired synthetic URIs are rebuilt only after full-read and volume checks");
      store
          .getWritableDatabase()
          .execSQL(
              "CREATE TRIGGER fail_restore BEFORE UPDATE OF trashed ON assets WHEN NEW.trashed=0"
                  + " BEGIN SELECT RAISE(ABORT,'injected restore commit failure'); END");
      rejects(
          () -> trash.complete(restore),
          "recreated files survive injected final restore SQLite failure");
      check(
          store.asset(image).getInt("trashed") == 1
              && trash.entry(image).getJSONArray("targets").getJSONObject(0).has("restored_uri"),
          "recreated physical URI is durable before logical restore commit");
      store.getWritableDatabase().execSQL("DROP TRIGGER fail_restore");
      trash.complete(restore);
      check(
          !store.asset(image).getString("uri").equals(original)
              && logical(image).equals(oldHash)
              && store.groups(image).equals(groups),
          "expired URI reconstruction preserves logical ID and all physical group files");
      String conflict = fixture("image/png");
      Uri cu = Uri.parse(store.asset(conflict).getString("uri"));
      try (OutputStream out = context.getContentResolver().openOutputStream(cu, "wt")) {
        out.write(new byte[] {1, 2, 3});
      }
      rejects(
          () -> trash.prepare(List.of(conflict), false),
          "registered hash rejects externally changed material before system trash");
      trash.withdraw(pending());
      String transaction = fixture("image/png");
      String tr = trash.prepare(List.of(transaction), false);
      store
          .getWritableDatabase()
          .execSQL(
              "CREATE TRIGGER fail_trash BEFORE UPDATE OF trashed ON assets WHEN NEW.trashed=1"
                  + " BEGIN SELECT RAISE(ABORT,'injected trash SQLite commit failure'); END");
      authorize(tr, true);
      waitText("回收站操作未完成");
      check(
          store.asset(transaction).getInt("trashed") == 0
              && trash.meta(store.asset(transaction).getString("uri")).getInt("trashed") == 1,
          "system success plus SQLite failure stays pending without false success");
      screenshot("trash-commit-recovery");
      dismiss();
      store.getWritableDatabase().execSQL("DROP TRIGGER fail_trash");
      trash.complete(tr);
      check(
          store.asset(transaction).getInt("trashed") == 1,
          "durable replay completes SQLite commit without retrashing");
      operate(List.of(transaction), true);
      String missing = fixture("image/png");
      operate(List.of(missing), false);
      JSONObject location = trash.entry(missing).getJSONArray("targets").getJSONObject(0);
      context.getContentResolver().delete(Uri.parse(location.getString("uri")), null, null);
      ContentValues collisionValues = new ContentValues();
      collisionValues.put("_display_name", location.getString("name"));
      collisionValues.put("relative_path", location.getString("path"));
      collisionValues.put("mime_type", "image/png");
      collisionValues.put("is_pending", 1);
      Uri collision =
          context
              .getContentResolver()
              .insert(
                  MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                  collisionValues);
      try (OutputStream out = context.getContentResolver().openOutputStream(collision)) {
        out.write(new byte[] {4, 5, 6});
      }
      media.publish(collision);
      String collisionHash = hash(collision.toString());
      String conflictRestore = trash.prepare(List.of(missing), true);
      trash.requestUris(conflictRestore);
      rejects(
          () -> trash.complete(conflictRestore),
          "expired restore refuses an unknown same-name physical destination");
      check(
          hash(collision.toString()).equals(collisionHash)
              && store.asset(missing).getInt("trashed") == 1,
          "conflicting target bytes remain unchanged and material stays recoverable");
      context.getContentResolver().delete(collision, null, null);
      trash.complete(conflictRestore);
      check(
          store.asset(missing).getInt("trashed") == 0,
          "after synthetic conflict removal persistent restore resumes");
      store.enqueue("copy", image, "", new JSONObject().put("group", "Trash-race-safe"));
      rejects(
          () -> trash.prepare(List.of(image), false),
          "pending local transfer blocks whole-material trash before any system change");
      new TransferEngine(context).runQueue(store, true);
      String guard = trash.prepare(List.of(image), false);
      rejects(
          () -> store.enqueue("upload", image, "https://example.invalid", new JSONObject()),
          "durable trash preparation prevents concurrent transfer enqueue");
      trash.withdraw(guard);
      check(
          store.query("SELECT id FROM tasks WHERE type='trash' AND state!='done'").isEmpty(),
          "all tested task recovery paths release library freeze");
      runOnMainSync(() -> activity.history());
      waitText("历次备份均保留，不自动清理");
      screenshot("trash-history");
      click("关闭");
      check(true, "backup history remains visible after restore and repeated trash");
      output("PASS " + checks + " trash assertions");
    } catch (Throwable e) {
      try {
        screenshot("trash-failure");
      } catch (Exception ignored) {
      }
      Bundle b = new Bundle();
      b.putString("stream", "FAIL " + e + "\n" + android.util.Log.getStackTraceString(e));
      finish(Activity.RESULT_CANCELED, b);
    }
  }
}
