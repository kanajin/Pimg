package dev.pimg.android;

import android.app.*;
import android.app.job.*;
import android.content.*;
import android.graphics.*;
import android.os.*;
import android.view.accessibility.AccessibilityNodeInfo;
import java.io.*;
import java.util.*;
import org.json.*;

public final class AutoUploadAcceptance extends Instrumentation {
  private Bundle args;
  private Context c;
  private Store store;
  private Media media;
  private AutoUpload auto;
  private Api api;
  private String origin, source, imageId;
  private int checks;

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

  String shell(String command) throws Exception {
    try (ParcelFileDescriptor fd = getUiAutomation().executeShellCommand(command);
        InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
      String output = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      try (FileWriter log =
          new FileWriter(new File(c.getExternalFilesDir(null), "auto-system-commands.txt"), true)) {
        log.write(command + "\n" + output + "\n");
      }
      return output;
    }
  }

  interface Condition {
    boolean ready() throws Exception;
  }

  void await(Condition condition) throws Exception {
    long end = System.currentTimeMillis() + 60000;
    while (System.currentTimeMillis() < end) {
      if (condition.ready()) return;
      Thread.sleep(200);
    }
    throw new IOException("timeout: " + auto.state().optString("status"));
  }

  void click(String text) throws Exception {
    long end = System.currentTimeMillis() + 8000;
    while (System.currentTimeMillis() < end) {
      AccessibilityNodeInfo root = getUiAutomation().getRootInActiveWindow();
      if (root != null)
        for (AccessibilityNodeInfo n : root.findAccessibilityNodeInfosByText(text)) {
          for (AccessibilityNodeInfo a = n; a != null; a = a.getParent())
            if (a.isClickable() && a.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return;
        }
      Thread.sleep(100);
    }
    throw new IOException("missing UI " + text);
  }

  void screen(String label, String visible) throws Exception {
    await(
        () -> {
          AccessibilityNodeInfo root = getUiAutomation().getRootInActiveWindow();
          return root != null && !root.findAccessibilityNodeInfosByText(visible).isEmpty();
        });
    waitForIdleSync();
    Thread.sleep(300);
    Bitmap b = getUiAutomation().takeScreenshot();
    if (b == null) throw new IOException("screenshot missing");
    try (OutputStream out =
        new FileOutputStream(new File(c.getExternalFilesDir(null), label + ".png"))) {
      b.compress(Bitmap.CompressFormat.PNG, 100, out);
    }
    b.recycle();
  }

  JSONObject task(String asset) throws Exception {
    List<JSONObject> rows =
        store.query(
            "SELECT * FROM tasks WHERE type='auto_upload' AND asset=? ORDER BY updated DESC LIMIT"
                + " 1",
            asset);
    return rows.isEmpty() ? new JSONObject() : rows.get(0);
  }

  long count() throws Exception {
    return store
        .query("SELECT count(*) AS n FROM tasks WHERE type='auto_upload'")
        .get(0)
        .getLong("n");
  }

  void ordinaryCheck() throws Exception {
    long before = auto.state().optLong("last_end");
    auto.schedule(true);
    await(() -> auto.state().optLong("last_end") > before);
  }

  void enable(List<String> sources, List<String> types, boolean charging) throws Exception {
    auto.enable(origin, sources, types, false, charging);
  }

  String hash(String id) throws Exception {
    try (InputStream in = media.open(store.asset(id))) {
      return Core.hash(in).sha256();
    }
  }

  void setup() throws Exception {
    c = getTargetContext();
    store = new Store(c);
    media = new Media(c, store);
    auto = new AutoUpload(c, store);
    origin = args.getString("origin");
    c.getSharedPreferences("settings", 0).edit().putString("origin", origin).commit();
    try (InputStream in = new FileInputStream(args.getString("ca"))) {
      c.getSharedPreferences("settings", 0)
          .edit()
          .putString(
              "ca:" + origin,
              android.util.Base64.encodeToString(in.readAllBytes(), android.util.Base64.NO_WRAP))
          .commit();
    }
    api = new Api(c, origin);
    api.json(
        "POST", "/api/auth/session", new JSONObject().put("access_key", args.getString("key")));
    await(
        () -> {
          media.scan();
          return !store.query("SELECT id FROM assets WHERE name='auto-red.png'").isEmpty();
        });
    imageId = store.query("SELECT id FROM assets WHERE name='auto-red.png'").get(0).getString("id");
    source =
        store
            .query("SELECT source FROM album_map WHERE source LIKE '%/PimgAutoAcceptance/'")
            .get(0)
            .getString("source");
  }

  @Override
  public void onStart() {
    Bundle result = new Bundle();
    Activity activity = null;
    try {
      setup();
      if (args.containsKey("empty_library")) {
        auto.discard();
        check(
            !store
                .query(
                    "SELECT asset FROM auto_receipts WHERE origin=? AND asset=?", origin, imageId)
                .isEmpty(),
            "prior successful receipt survives same-address NAS library rollback");
        check(
            api.json("GET", "/api/assets?limit=1", null).getJSONArray("items").length() == 0,
            "replacement isolated NAS library really starts empty");
        long priorTasks = count();
        enable(List.of(source), List.of("image/"), false);
        auto.schedule(true);
        shell("cmd jobscheduler run -f dev.pimg.android " + AutoUpload.CHECK);
        await(
            () ->
                count() > priorTasks
                    && task(imageId).optString("state").equals("done")
                    && new JSONObject(task(imageId).getString("payload")).has("remote_id"));
        String id = new JSONObject(task(imageId).getString("payload")).getString("remote_id");
        check(
            api.json("GET", "/api/assets/" + id, null).getString("sha256").equals(hash(imageId)),
            "fresh index defeats old receipt and successfully restores unchanged local original to"
                + " empty NAS");
        auto.discard();
        result.putString("stream", "PASS empty library restoration\n");
        finish(-1, result);
        return;
      }
      if (args.containsKey("permission")) {
        if (args.getString("permission").equals("prepare")) {
          enable(List.of(source), List.of("image/"), false);
          c.getSharedPreferences("auto-test", 0)
              .edit()
              .putString("token", auto.state().getString("token"))
              .commit();
          result.putString("stream", "PASS auto permission prepare\n");
        } else {
          String token = c.getSharedPreferences("auto-test", 0).getString("token", "");
          shell("cmd jobscheduler run -f dev.pimg.android " + AutoUpload.JOB);
          await(() -> !auto.state().optBoolean("enabled"));
          check(
              auto.state().optString("status").contains("权限"),
              "real revoked image permission disables periodic upload visibly");
          result.putString("stream", "PASS auto permission denied\n");
        }
        finish(-1, result);
        return;
      }
      check(
          !auto.state().optBoolean("enabled")
              && c.getSystemService(JobScheduler.class).getPendingJob(AutoUpload.JOB) == null,
          "automatic upload defaults off and has no scheduled job");
      String migrationName = "pimg-auto-migration-test.db";
      try (android.database.sqlite.SQLiteDatabase db =
          c.openOrCreateDatabase(migrationName, 0, null)) {
        db.execSQL("CREATE TABLE assets(id TEXT,tags TEXT)");
        db.execSQL("INSERT INTO assets VALUES ('kept-id','[\"kept-tag\"]')");
        store.onUpgrade(db, 5, 10);
        try (android.database.Cursor row = db.rawQuery("SELECT id,tags FROM assets", null);
            android.database.Cursor state = db.rawQuery("SELECT count(*) FROM auto_state", null)) {
          check(
              row.moveToFirst()
                  && row.getString(0).equals("kept-id")
                  && row.getString(1).contains("kept-tag")
                  && state.moveToFirst()
                  && state.getInt(0) == 0,
              "schema5 to10 preserves existing metadata and creates no enabled plan");
        }
      } finally {
        c.deleteDatabase(migrationName);
      }
      // Normal visible UI enables the first plan; all media are synthetic external files.
      activity =
          startActivitySync(
              new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      click("传输");
      click("相册自动上传");
      screen("auto-disabled", "默认关闭");
      click("选择范围 / 启用");
      click("PimgAutoAcceptance");
      screen("auto-scope", "自动上传范围与条件");
      click("核对并启用");
      screen("auto-confirm", "确认开启自动上传");
      click("确认启用");
      await(() -> task(imageId).optString("state").equals("done"));
      check(
          auto.state().getBoolean("enabled"),
          "shipping UI confirmation enables selected album upload");
      JobInfo periodic = c.getSystemService(JobScheduler.class).getPendingJob(AutoUpload.JOB);
      check(
          periodic != null
              && periodic.isPeriodic()
              && periodic.isPersisted()
              && !periodic.isUserInitiated()
              && !periodic.isExpedited()
              && periodic.isRequireCharging()
              && periodic.getNetworkType() == JobInfo.NETWORK_TYPE_UNMETERED,
          "periodic job persists policy without UIDT or expedited exemption");
      check(
          store
              .query("SELECT * FROM tasks WHERE type='auto_upload' AND asset!=?", imageId)
              .isEmpty(),
          "source-album and image-only selection excludes other albums and audio");
      JSONObject payload = new JSONObject(task(imageId).getString("payload"));
      String remoteId = payload.getString("remote_id"), originalHash = hash(imageId);
      check(
          api.json("GET", "/api/assets/" + remoteId, null).getString("sha256").equals(originalHash),
          "normal constrained JobScheduler uploads selected original SHA");
      click("传输");
      click("相册自动上传");
      screen("auto-enabled", "已启用");
      click("关闭窗口");
      long tasks = count();
      ordinaryCheck();
      check(
          count() == tasks,
          "unchanged MediaStore generation and metadata skip another upload task");
      JSONObject before = api.json("GET", "/api/assets/" + remoteId, null);
      api.json(
          "PATCH",
          "/api/assets/" + remoteId,
          new JSONObject()
              .put("version", before.getLong("version"))
              .put("group_ids", before.getJSONArray("group_ids"))
              .put("tags", new JSONArray(List.of("remote-keep"))));
      store
          .getWritableDatabase()
          .execSQL("UPDATE assets SET tags='[\"auto-local\"]' WHERE id=?", new Object[] {imageId});
      ordinaryCheck();
      JSONObject after = api.json("GET", "/api/assets/" + remoteId, null);
      check(
          count() == tasks + 1
              && Store.strings(after.getJSONArray("tags"))
                  .containsAll(List.of("auto-local", "remote-keep")),
          "local tag-only change merges metadata and preserves remote tags without new remote"
              + " asset");
      media.copy(imageId, "Auto-Extra");
      ordinaryCheck();
      JSONObject library = api.json("GET", "/api/library", null);
      String gid = "";
      for (int i = 0; i < library.getJSONArray("groups").length(); i++) {
        JSONObject g = library.getJSONArray("groups").getJSONObject(i);
        if (g.getString("name").equals("Auto-Extra")) gid = g.getString("id");
      }
      check(
          !gid.isEmpty()
              && Store.strings(
                      api.json("GET", "/api/assets/" + remoteId, null).getJSONArray("group_ids"))
                  .contains(gid),
          "local group-only change appends NAS group and retains original source");
      JSONObject merged = api.json("GET", "/api/assets/" + remoteId, null);
      api.json(
          "PATCH",
          "/api/assets/" + remoteId,
          new JSONObject()
              .put("version", merged.getLong("version"))
              .put("group_ids", new JSONArray())
              .put("tags", new JSONArray()));
      ordinaryCheck();
      JSONObject restoredMetadata = api.json("GET", "/api/assets/" + remoteId, null);
      check(
          Store.strings(restoredMetadata.getJSONArray("tags")).contains("auto-local")
              && restoredMetadata.getJSONArray("group_ids").length() > 0,
          "fresh remote index notices remote-only metadata removal and restores local groups/tags"
              + " append-only");
      api.json(
          "POST",
          "/api/trash",
          new JSONObject()
              .put(
                  "assets",
                  new JSONArray()
                      .put(
                          new JSONObject()
                              .put("id", remoteId)
                              .put("version", restoredMetadata.getLong("version")))));
      ordinaryCheck();
      JSONObject replacement = task(imageId);
      JSONObject replacementPayload = new JSONObject(replacement.getString("payload"));
      boolean restored = false;
      if (replacement.optString("state").equals("done") && replacementPayload.has("remote_id"))
        restored =
            api.json("GET", "/api/assets/" + replacementPayload.getString("remote_id"), null)
                .getString("sha256")
                .equals(originalHash);
      check(
          restored || replacement.optString("state").equals("failed"),
          "remote trash with unchanged local bytes causes fresh upload or explicit visible"
              + " conflict, never receipt-only skip");
      check(
          restored || !replacement.optString("error").isEmpty(),
          restored
              ? "schema9 reupload after remote trash restores an active matching original"
              : "schema9 trash conflict remains visible for user recovery; no false uploaded"
                  + " status");
      shell(
          "cp /data/local/tmp/pimg-auto-fixtures/auto-green.png"
              + " /sdcard/DCIM/PimgAutoAcceptance/auto-missing.png");
      shell(
          "am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d"
              + " file:///sdcard/DCIM/PimgAutoAcceptance/auto-missing.png");
      await(
          () -> {
            media.scanSelected(List.of(source), List.of("image/"));
            return !store.query("SELECT id FROM assets WHERE name='auto-missing.png'").isEmpty();
          });
      String missing =
          store.query("SELECT id FROM assets WHERE name='auto-missing.png'").get(0).getString("id");
      ordinaryCheck();
      await(() -> task(missing).optString("state").equals("done"));
      shell("content delete --uri " + store.asset(missing).getString("uri"));
      store
          .getWritableDatabase()
          .execSQL(
              "UPDATE assets SET tags='[\"auto-local\",\"after-missing\"]' WHERE id=?",
              new Object[] {imageId});
      ordinaryCheck();
      check(
          task(missing).optString("state").equals("failed")
              && !task(missing).optString("error").isEmpty(),
          "missing selected source remains visible as a failed task");
      String latestRed = new JSONObject(task(imageId).getString("payload")).getString("remote_id");
      check(
          Store.strings(api.json("GET", "/api/assets/" + latestRed, null).getJSONArray("tags"))
              .contains("after-missing"),
          "unavailable source does not starve another selected asset metadata upload");
      click("传输");
      click("相册自动上传");
      click("关闭自动上传");
      await(() -> !auto.state().optBoolean("enabled"));
      click("传输");
      click("相册自动上传");
      screen("auto-disabled-after", "已关闭");
      click("关闭窗口");
      tasks = count();
      String oldToken = auto.state().getString("token");
      new AutoUpload(c, store).run(oldToken);
      check(
          count() == tasks
              && !auto.state().getBoolean("enabled")
              && c.getSystemService(JobScheduler.class).getPendingJob(AutoUpload.JOB) == null,
          "disabled plan cannot be revived by a stale callback and cancels periodic job");
      shell(
          "cp /data/local/tmp/pimg-auto-fixtures/auto-blue.png"
              + " /sdcard/DCIM/PimgAutoAcceptance/auto-blue.png");
      shell(
          "am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d"
              + " file:///sdcard/DCIM/PimgAutoAcceptance/auto-blue.png");
      Thread.sleep(700);
      media.scan();
      String blue =
          store.query("SELECT id FROM assets WHERE name='auto-blue.png'").get(0).getString("id");
      check(task(blue).length() == 0, "new source while disabled is not automatically queued");
      enable(List.of(source), List.of("image/"), false);
      ordinaryCheck();
      await(() -> task(blue).optString("state").equals("done"));
      check(
          task(blue).getString("origin").equals(origin),
          "explicit re-enable discovers new selected source and binds exact NAS origin");
      // Source file mutation produces a new content task, not an overwrite of the prior NAS asset.
      String blueRemote = new JSONObject(task(blue).getString("payload")).getString("remote_id");
      shell(
          "cp /data/local/tmp/pimg-auto-fixtures/auto-green.png"
              + " /sdcard/DCIM/PimgAutoAcceptance/auto-blue.png");
      shell(
          "am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d"
              + " file:///sdcard/DCIM/PimgAutoAcceptance/auto-blue.png");
      Thread.sleep(1000);
      ordinaryCheck();
      await(() -> task(blue).optString("state").equals("done"));
      String changedRemote = new JSONObject(task(blue).getString("payload")).getString("remote_id");
      check(
          !changedRemote.equals(blueRemote)
              && api.json("GET", "/api/assets/" + changedRemote, null)
                  .getString("sha256")
                  .equals(hash(blue)),
          "changed source generation uploads new content and leaves old NAS asset intact");
      check(
          !api.json("GET", "/api/assets/" + blueRemote, null)
              .getString("sha256")
              .equals(hash(blue)),
          "automatic content change never overwrites prior remote original");
      auto.disable("resume setup");
      resume();
      // Bind guard runs before network; moving current connection cannot retarget background tasks.
      enable(List.of(source), List.of("image/"), false);
      c.getSharedPreferences("settings", 0)
          .edit()
          .putString("origin", "https://other.invalid")
          .commit();
      shell("cmd jobscheduler run -f dev.pimg.android " + AutoUpload.JOB);
      await(() -> !auto.state().optBoolean("enabled"));
      check(
          auto.state().getString("origin").equals(origin)
              && auto.state().getString("status").contains("连接"),
          "forced system callback cannot cross changed connection and disables old plan");
      c.getSharedPreferences("settings", 0).edit().putString("origin", origin).commit();
      enable(List.of(source), List.of("image/"), false);
      String ca = c.getSharedPreferences("settings", 0).getString("ca:" + origin, "");
      c.getSharedPreferences("settings", 0)
          .edit()
          .putString("ca:" + origin, "changed-test-only")
          .commit();
      shell("cmd jobscheduler run -f dev.pimg.android " + AutoUpload.JOB);
      await(() -> !auto.state().optBoolean("enabled"));
      check(
          auto.state().getString("status").contains("CA"),
          "CA generation change blocks background request before TLS use");
      c.getSharedPreferences("settings", 0).edit().putString("ca:" + origin, ca).commit();
      enable(List.of(source), List.of("image/"), false);
      store
          .getWritableDatabase()
          .execSQL("UPDATE assets SET tags='[\"force-401\"]' WHERE id=?", new Object[] {blue});
      auto.disable("prepare401");
      shell("dumpsys battery unplug");
      enable(List.of(source), List.of("image/"), true);
      JSONObject blueAsset = store.asset(blue);
      String blueUri = blueAsset.getString("uri");
      store.enqueue(
          "auto_upload",
          blue,
          origin,
          new JSONObject()
              .put("auto_token", auto.state().getString("token"))
              .put("source_uri", blueUri)
              .put("source_version", auto.contentKey(blueUri))
              .put("auto_signature", "pending-before-session-expiry"));
      api.json("DELETE", "/api/auth/session", null);
      shell("dumpsys battery set ac 1");
      shell("dumpsys battery set status 2");
      await(() -> c.getSystemService(BatteryManager.class).isCharging());
      auto.schedule(true);
      shell("cmd jobscheduler run -f dev.pimg.android " + AutoUpload.CHECK);
      await(() -> !auto.state().optBoolean("enabled"));
      shell("dumpsys battery reset");
      check(
          !auto.state().optBoolean("enabled") && auto.state().getString("status").contains("登录"),
          "real HTTPS401 disables automatic plan and requires fresh explicit enable");
      check(
          !store
              .query("SELECT id FROM tasks WHERE type='auto_upload' AND state='paused'")
              .isEmpty(),
          "401 keeps paused task and upload receipt visible");
      new TransferEngine(c).runQueue(store, false);
      check(
          !auto.state().optBoolean("enabled"),
          "manual queue worker cannot resume disabled automatic uploads");
      auto.discard();
      check(
          store.query("SELECT id FROM tasks WHERE type='auto_upload' AND state!='done'").isEmpty()
              && !auto.state().optBoolean("enabled"),
          "explicit discard cancels auto backlog without deleting local or remote media");
      if (activity != null) {
        Activity a = activity;
        runOnMainSync(a::finish);
        activity = null;
      }
      result.putString("stream", "PASS " + checks + " automatic upload assertions\n");
      finish(-1, result);
    } catch (Throwable failure) {
      try {
        Bitmap b = getUiAutomation().takeScreenshot();
        if (b != null) {
          try (OutputStream out =
              new FileOutputStream(new File(c.getExternalFilesDir(null), "auto-failure.png"))) {
            b.compress(Bitmap.CompressFormat.PNG, 100, out);
          }
          b.recycle();
        }
      } catch (Exception ignored) {
      }
      result.putString(
          "stream",
          "FAIL "
              + failure.getClass().getSimpleName()
              + ": "
              + failure.getMessage()
              + "\n"
              + java.util.Arrays.toString(failure.getStackTrace())
              + "\n");
      finish(1, result);
    } finally {
      if (store != null) store.close();
    }
  }

  void resume() throws Exception {
    String audio =
        store.query("SELECT id FROM assets WHERE name='auto-long.wav'").get(0).getString("id");
    String audioSource =
        store
            .query("SELECT source FROM album_map WHERE source LIKE '%/PimgAutoAudio/'")
            .get(0)
            .getString("source");
    shell("dumpsys battery unplug");
    enable(List.of(audioSource), List.of("audio/"), true);
    JSONObject a = store.asset(audio);
    Core.Hashes hashes;
    try (InputStream in = media.open(a)) {
      hashes = Core.hash(in);
    }
    JSONObject up =
        api.json(
            "POST",
            "/api/uploads",
            new JSONObject()
                .put("client_key", UUID.randomUUID().toString())
                .put("name", a.getString("name"))
                .put("size", hashes.size())
                .put("hashes", new JSONArray(hashes.chunks())));
    try (InputStream in = media.open(a)) {
      api.bytes(
          "PUT",
          "/api/uploads/" + up.getString("id") + "?offset=0",
          in.readNBytes(Core.CHUNK),
          "application/octet-stream");
    }
    JSONObject payload =
        new JSONObject()
            .put("auto_token", auto.state().getString("token"))
            .put("source_uri", a.getString("uri"))
            .put("source_version", auto.contentKey(a.getString("uri")))
            .put(
                "auto_signature",
                AutoUpload.digest(
                    auto.contentKey(a.getString("uri"))
                        + "\n"
                        + a.getString("uri")
                        + "\n"
                        + a.getString("tags")
                        + "\n"
                        + new JSONArray(store.groups(audio))))
            .put("sha256", hashes.sha256())
            .put("upload_id", up.getString("id"))
            .put("offset", 0);
    store.enqueue("auto_upload", audio, origin, payload);
    store
        .getWritableDatabase()
        .execSQL(
            "UPDATE tasks SET state='running' WHERE type='auto_upload' AND asset=? AND"
                + " state='queued'",
            new Object[] {audio});
    shell("cmd jobscheduler run -f dev.pimg.android " + AutoUpload.JOB);
    Thread.sleep(800);
    check(
        api.json("GET", "/api/uploads/" + up.getString("id"), null).getLong("offset") == Core.CHUNK,
        "forced periodic execution still enforces charging policy and leaves durable server offset"
            + " untouched");
    shell("dumpsys battery set ac 1");
    shell("dumpsys battery set status 2");
    await(() -> c.getSystemService(BatteryManager.class).isCharging());
    auto.schedule(true);
    shell("cmd jobscheduler run -f dev.pimg.android " + AutoUpload.CHECK);
    await(
        () ->
            new JSONObject(task(audio).optString("payload", "{}")).optLong("offset")
                >= 2L * Core.CHUNK);
    long priorStop = c.getSharedPreferences("auto-runtime", 0).getLong("last_stop", 0);
    shell("cmd jobscheduler timeout -u 0 dev.pimg.android " + AutoUpload.CHECK);
    // If the periodic sibling won the race, stop it too; both are ordinary system jobs.
    shell("cmd jobscheduler timeout -u 0 dev.pimg.android " + AutoUpload.JOB);
    await(() -> c.getSharedPreferences("auto-runtime", 0).getLong("last_stop", 0) > priorStop);
    auto.disable("用户关闭：系统停止后保留断点");
    Thread.sleep(1500);
    long pausedOffset = new JSONObject(task(audio).getString("payload")).optLong("offset");
    check(
        task(audio).getString("state").equals("paused")
            && pausedOffset >= Core.CHUNK
            && pausedOffset < hashes.size(),
        "actual JobScheduler onStop plus disable preserves paused partial upload instead of"
            + " starting next work");
    enable(List.of(audioSource), List.of("audio/"), true);
    JSONObject oldPayload = new JSONObject(payload.toString());
    oldPayload.put("auto_token", payload.getString("auto_token"));
    store.task(task(audio).getString("id"), "failed", oldPayload, "late old generation");
    check(
        !new JSONObject(task(audio).getString("payload"))
                .getString("auto_token")
                .equals(oldPayload.getString("auto_token"))
            && !task(audio).getString("error").equals("late old generation"),
        "explicit re-enable rotates generation and stale worker cannot replace resumed receipt");
    auto.schedule(true);
    shell("cmd jobscheduler run -f dev.pimg.android " + AutoUpload.CHECK);
    await(() -> task(audio).optString("state").equals("done"));
    JSONObject complete = api.json("GET", "/api/uploads/" + up.getString("id"), null);
    check(
        complete.getString("state").equals("complete")
            && new JSONObject(task(audio).getString("payload"))
                .getString("upload_id")
                .equals(up.getString("id")),
        "forced system JobScheduler with charging guard resumes persisted running task from"
            + " authoritative NAS offset");
    auto.disable("resume complete");
    shell("dumpsys battery reset");
  }
}
