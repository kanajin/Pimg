package dev.pimg.android;

import android.app.Instrumentation;
import android.content.*;
import android.graphics.*;
import android.net.Uri;
import android.os.Bundle;
import java.io.*;
import java.util.*;
import org.json.*;

public final class Acceptance extends Instrumentation {
  private Bundle args;
  private int passed = 0;

  @Override
  public void onCreate(Bundle arguments) {
    args = arguments;
    start();
  }

  private void check(boolean value, String message) throws Exception {
    if (!value) throw new Exception("FAIL: " + message);
    passed++;
    Bundle status = new Bundle();
    status.putString("stream", "PASS: " + message + "\n");
    sendStatus(0, status);
  }

  @Override
  public void onStart() {
    if (args != null && args.containsKey("probe")) {
      permissionProbe();
      return;
    }
    Bundle result = new Bundle();
    try {
      Context c = getTargetContext();
      try (Store store = new Store(c)) {
        Media media = new Media(c, store);
        String name = "pimg-test-" + UUID.randomUUID() + ".png";
        Uri uri = media.create(name, "image/png", "未分组");
        Bitmap b = Bitmap.createBitmap(40, 24, Bitmap.Config.ARGB_8888);
        b.eraseColor(Color.rgb(20, 150, 110));
        try (OutputStream out = c.getContentResolver().openOutputStream(uri, "wt")) {
          b.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
        b.recycle();
        media.publish(uri);
        media.scan();
        List<JSONObject> found = store.query("SELECT * FROM assets WHERE uri=?", uri.toString());
        check(found.size() == 1, "MediaStore scan discovers owned PNG without broad permission");
        String id = found.get(0).getString("id");
        String a = "Test-A", other = "Test-B";
        media.copy(id, a);
        media.copy(id, other);
        media.copy(id, a);
        check(
            store.groups(id).equals(List.of(a, other)),
            "append groups retains old membership and retry is idempotent");
        Core.Hashes original;
        try (InputStream in = media.open(store.asset(id))) {
          original = Core.hash(in);
        }
        Set<String> uris = new HashSet<>();
        for (JSONObject copy : store.query("SELECT * FROM copies WHERE asset=?", id)) {
          uris.add(copy.getString("uri"));
          try (InputStream in =
              c.getContentResolver().openInputStream(Uri.parse(copy.getString("uri")))) {
            check(
                Core.hash(in).sha256().equals(original.sha256()),
                "each group owns a matching real media file");
          }
        }
        check(
            uris.size() == 2 && !uris.contains(uri.toString()),
            "group copies have distinct URIs and preserve source");
        media.scan();
        check(
            store.query("SELECT * FROM assets WHERE name=?", name).size() == 1,
            "rescan does not duplicate managed copies");
        store
            .getWritableDatabase()
            .execSQL(
                "UPDATE assets SET tags=? WHERE id=?",
                new Object[] {new JSONArray(List.of("shared")).toString(), id});
        check(
            new JSONArray(store.asset(id).getString("tags")).getString(0).equals("shared"),
            "shared logical tags persist");
        store.enqueue("copy", id, "", new JSONObject().put("group", "Queue-C"));
        store.enqueue("copy", id, "", new JSONObject().put("group", "Queue-D"));
        store.enqueue("copy", id, "", new JSONObject().put("group", "Queue-C"));
        check(
            store.query("SELECT id FROM tasks WHERE type='copy' AND asset=?", id).size() == 2,
            "queue permits two groups and deduplicates exact repeat");
        new TransferEngine(c).runQueue(store, true);
        check(store.groups(id).size() == 4, "durable local queue executes offline");
        Secrets secrets = new Secrets(c);
        secrets.save("https://test.invalid", "__Host-pimg-session=synthetic-only");
        check(
            secrets.read("https://test.invalid").equals("__Host-pimg-session=synthetic-only"),
            "Keystore encrypted session round trip");
        check(
            !c.getSharedPreferences("sessions", 0)
                .getString("https://test.invalid", "")
                .contains("synthetic-only"),
            "saved session is not plaintext");
        if (args != null && args.containsKey("origin")) remote(c, store, id, original);
        recovery(c, store, id);
        scheduling(c, store, id);
        if (args != null && args.containsKey("origin")) allPages(c, store);
        result.putString("stream", "PASS " + passed + " Android integration assertions\n");
        finish(-1, result);
      }
    } catch (Exception e) {
      result.putString(
          "stream", "FAIL " + e.getClass().getSimpleName() + ": " + e.getMessage() + "\n");
      finish(1, result);
    }
  }

  private void remote(Context c, Store store, String id, Core.Hashes hashes) throws Exception {
    // Test-only arguments and synthetic CA never enter the shipping APK.
    String origin = Core.origin(args.getString("origin"));
    try (InputStream in = new FileInputStream(args.getString("ca"))) {
      byte[] cert = in.readAllBytes();
      c.getSharedPreferences("settings", 0)
          .edit()
          .putString(
              "ca:" + origin, android.util.Base64.encodeToString(cert, android.util.Base64.NO_WRAP))
          .commit();
    }
    Api api = new Api(c, origin);
    api.json(
        "POST", "/api/auth/session", new JSONObject().put("access_key", args.getString("key")));
    api.index(store);
    store.enqueue("upload", id, origin, new JSONObject());
    new TransferEngine(c).runQueue(store, false);
    JSONObject task =
        store
            .query("SELECT * FROM tasks WHERE asset=? AND type='upload' ORDER BY updated DESC", id)
            .get(0);
    check(
        task.getString("state").equals("done"),
        "real HTTPS resumable upload finishes: " + task.getString("error"));
    JSONObject payload = new JSONObject(task.getString("payload"));
    String remoteId = payload.getString("remote_id");
    JSONObject remote = api.json("GET", "/api/assets/" + remoteId, null);
    check(
        remote.getString("sha256").equals(hashes.sha256()),
        "NAS protocol full content hash matches");
    check(
        remote.getJSONArray("group_ids").length() >= 4,
        "local group metadata uploaded as real server copies");
    check(
        remote.getJSONArray("tags").getString(0).equals("shared"), "shared tags merged to server");
    long beforeRepeat = api.json("GET", "/api/library", null).getLong("total");
    String preserved = api.ensureGroup("Remote-existing");
    api.json(
        "POST",
        "/api/groups/" + preserved + "/assets",
        new JSONObject().put("asset_ids", new JSONArray().put(remoteId)));
    store.enqueue("upload", id, origin, new JSONObject());
    new TransferEngine(c).runQueue(store, false);
    remote = api.json("GET", "/api/assets/" + remoteId, null);
    check(
        remote.getJSONArray("group_ids").length() >= 5,
        "repeat upload keeps remote-only membership");
    long total = api.json("GET", "/api/library", null).getLong("total");
    check(total == beforeRepeat, "repeat upload creates no duplicate logical asset");
    check(
        store
                .query("SELECT id FROM remote WHERE origin=? AND hash=?", origin, hashes.sha256())
                .size()
            == 1,
        "hash index contains one remote logical asset for repeated content");
    // Use a clean local DB entry so download must exercise HTTPS bytes, not local hash reuse.
    store.getWritableDatabase().execSQL("UPDATE assets SET hash='' WHERE id=?", new Object[] {id});
    JSONObject download =
        new JSONObject()
            .put("remote", remote)
            .put("groups", new JSONArray(List.of("Download-A", "Download-B")));
    store.enqueue("download", remoteId, origin, download);
    new TransferEngine(c).runQueue(store, false);
    JSONObject down =
        store.query("SELECT * FROM tasks WHERE type='download' AND asset=?", remoteId).get(0);
    check(
        down.getString("state").equals("done"),
        "HTTPS batch-download pipeline finishes: " + down.getString("error"));
    String local = new JSONObject(down.getString("payload")).getString("local_id");
    try (InputStream in = new Media(c, store).open(store.asset(local))) {
      check(
          Core.hash(in).sha256().equals(hashes.sha256()),
          "download verifies full SHA before publication");
    }
    check(store.groups(local).size() == 2, "download materializes each local group");
  }

  private void recovery(Context c, Store store, String id) throws Exception {
    Media media = new Media(c, store);
    JSONObject first =
        store.query("SELECT * FROM copies WHERE asset=? AND group_name='Test-A'", id).get(0);
    Uri uri = Uri.parse(first.getString("uri"));
    c.getContentResolver().delete(uri, null, null);
    media.copy(id, "Test-A");
    String rebuilt =
        store
            .query("SELECT uri FROM copies WHERE asset=? AND group_name='Test-A'", id)
            .get(0)
            .getString("uri");
    check(
        !rebuilt.equals(uri.toString()),
        "missing managed copy is rebuilt instead of false success");
    byte[] altered = {4, 3, 2, 1};
    try (OutputStream out = c.getContentResolver().openOutputStream(Uri.parse(rebuilt), "wt")) {
      out.write(altered);
    }
    boolean conflict = false;
    try {
      media.copy(id, "Test-A");
    } catch (IOException expected) {
      conflict = true;
    }
    check(conflict, "external copy modification stops with a conflict");
    try (InputStream in = c.getContentResolver().openInputStream(Uri.parse(rebuilt))) {
      check(
          Arrays.equals(in.readAllBytes(), altered), "external modified bytes are not overwritten");
    }
    c.getContentResolver().delete(Uri.parse(rebuilt), null, null);
    media.copy(id, "Test-A");
    String interrupted =
        store
            .query("SELECT uri FROM copies WHERE asset=? AND group_name='Test-A'", id)
            .get(0)
            .getString("uri");
    store
        .getWritableDatabase()
        .execSQL(
            "UPDATE copies SET state='pending' WHERE asset=? AND group_name='Test-A'",
            new Object[] {id});
    try (OutputStream out = c.getContentResolver().openOutputStream(Uri.parse(interrupted), "wt")) {
      out.write(altered);
    }
    boolean publicationConflict = false;
    try {
      media.copy(id, "Test-A");
    } catch (IOException expected) {
      publicationConflict = true;
    }
    try (InputStream in = c.getContentResolver().openInputStream(Uri.parse(interrupted))) {
      check(
          publicationConflict && Arrays.equals(in.readAllBytes(), altered),
          "published-before-DB-commit recovery never overwrites external modifications");
    }
    c.getContentResolver().delete(Uri.parse(interrupted), null, null);
    media.copy(id, "Test-A");
    String a = media.albumGroup("external_primary", "DCIM/Camera/");
    String b = media.albumGroup("external_primary", "Pictures/Camera/");
    String otherVolume = media.albumGroup("sd-test", "DCIM/Camera/");
    String flattenedCollision = media.albumGroup("external_primary", "DCIM · Camera/");
    check(
        new HashSet<>(List.of(a, b, otherVolume, flattenedCollision)).size() == 4,
        "same leaf, different volume and flattened path collisions stay separate");
    check(
        media.albumGroup("external_primary", "DCIM/Camera/").equals(a),
        "album mapping survives repeated scan");
    String longPath = "Pictures/" + "长".repeat(100) + "/";
    String longA = media.albumGroup("external_primary", longPath + "A/");
    String longB = media.albumGroup("external_primary", longPath + "B/");
    check(
        !longA.equals(longB)
            && longA.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 180,
        "long album names truncate safely without merging");
    store.enqueue("copy", id, "", new JSONObject().put("group", "Paused-only"));
    JSONObject paused =
        store
            .query(
                "SELECT * FROM tasks WHERE asset=? AND"
                    + " json_extract(payload,'$.group')='Paused-only' ORDER BY updated DESC LIMIT"
                    + " 1",
                id)
            .get(0);
    store
        .getWritableDatabase()
        .execSQL(
            "UPDATE tasks SET state='paused' WHERE id=?", new Object[] {paused.getString("id")});
    store.task(
        paused.getString("id"),
        "queued",
        new JSONObject().put("group", "Paused-only").put("offset", 123),
        "interrupted");
    new TransferEngine(c).runQueue(store, true);
    JSONObject after = store.query("SELECT * FROM tasks WHERE id=?", paused.getString("id")).get(0);
    check(
        after.getString("state").equals("paused")
            && new JSONObject(after.getString("payload")).getInt("offset") == 123,
        "pause wins worker race while latest progress is retained");
    check(!store.groups(id).contains("Paused-only"), "paused queue item is not executed");
  }

  private void scheduling(Context c, Store store, String id) throws Exception {
    android.app.Activity activity =
        startActivitySync(
            new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    store.enqueue("copy", id, "", new JSONObject().put("group", "Scheduled"));
    runOnMainSync(
        () -> {
          try {
            TransferService.scheduleLocal(activity);
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
        });
    long deadline = System.currentTimeMillis() + 30000;
    while (System.currentTimeMillis() < deadline && !store.groups(id).contains("Scheduled"))
      Thread.sleep(200);
    check(
        store.groups(id).contains("Scheduled"), "real JobScheduler executes expedited local copy");
    if (args != null && args.containsKey("origin")) {
      String server = Core.origin(args.getString("origin"));
      store.enqueue("upload", id, server, new JSONObject());
      // The intentionally paused local task prevents sync until it is explicitly resumed.
      store
          .getWritableDatabase()
          .execSQL(
              "UPDATE tasks SET state='done' WHERE asset=? AND state='paused'", new Object[] {id});
      String task =
          store
              .query(
                  "SELECT id FROM tasks WHERE asset=? AND type='upload' AND state='queued' ORDER BY"
                      + " updated DESC LIMIT 1",
                  id)
              .get(0)
              .getString("id");
      runOnMainSync(
          () -> {
            try {
              TransferService.schedule(activity);
            } catch (Exception e) {
              throw new RuntimeException(e);
            }
          });
      deadline = System.currentTimeMillis() + 30000;
      String state = "queued";
      while (System.currentTimeMillis() < deadline) {
        state = store.query("SELECT state FROM tasks WHERE id=?", task).get(0).getString("state");
        if (state.equals("done") || state.equals("failed")) break;
        Thread.sleep(200);
      }
      check(
          state.equals("done"),
          "real user-initiated JobScheduler uploads with required notification");
      resume(c, store, new Api(c, server));
    }
    runOnMainSync(activity::finish);
  }

  private void resume(Context c, Store store, Api api) throws Exception {
    Media media = new Media(c, store);
    String name = "resume-" + UUID.randomUUID() + ".wav";
    Uri uri = media.create(name, "audio/wav", "未分组");
    int pcm = Core.CHUNK + 65536;
    java.nio.ByteBuffer header =
        java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    header
        .put("RIFF".getBytes())
        .putInt(pcm + 36)
        .put("WAVEfmt ".getBytes())
        .putInt(16)
        .putShort((short) 1)
        .putShort((short) 1)
        .putInt(48000)
        .putInt(96000)
        .putShort((short) 2)
        .putShort((short) 16)
        .put("data".getBytes())
        .putInt(pcm);
    try (OutputStream out = c.getContentResolver().openOutputStream(uri, "wt")) {
      out.write(header.array());
      byte[] block = new byte[65536];
      new Random(System.nanoTime()).nextBytes(block);
      for (int written = 0; written < pcm; written += block.length)
        out.write(block, 0, Math.min(block.length, pcm - written));
    }
    media.publish(uri);
    media.scan();
    String id =
        store.query("SELECT id FROM assets WHERE uri=?", uri.toString()).get(0).getString("id");
    Core.Hashes hash;
    try (InputStream in = media.open(store.asset(id))) {
      hash = Core.hash(in);
    }
    store.enqueue("upload", id, api.origin, new JSONObject());
    JSONObject task =
        store
            .query(
                "SELECT * FROM tasks WHERE asset=? AND type='upload' ORDER BY updated DESC LIMIT 1",
                id)
            .get(0);
    JSONObject created =
        api.json(
            "POST",
            "/api/uploads",
            new JSONObject()
                .put("client_key", task.getString("id"))
                .put("name", name)
                .put("size", hash.size())
                .put("hashes", new JSONArray(hash.chunks())));
    byte[] first;
    try (InputStream in = media.open(store.asset(id))) {
      first = in.readNBytes(Core.CHUNK);
    }
    JSONObject acknowledged =
        api.bytes(
            "PUT",
            "/api/uploads/" + created.getString("id") + "?offset=0",
            first,
            "application/octet-stream");
    check(
        acknowledged.getLong("offset") == Core.CHUNK,
        "server durably acknowledges first 4MiB block");
    JSONObject payload =
        new JSONObject().put("upload_id", created.getString("id")).put("sha256", hash.sha256());
    store.task(task.getString("id"), "queued", payload, "");
    new TransferEngine(c).runQueue(store, false);
    task = store.query("SELECT * FROM tasks WHERE id=?", task.getString("id")).get(0);
    check(
        task.getString("state").equals("done"),
        "upload resumes from server-confirmed offset after lost local acknowledgement");
    payload = new JSONObject(task.getString("payload"));
    JSONObject remote = api.json("GET", "/api/assets/" + payload.getString("remote_id"), null);
    check(remote.getString("sha256").equals(hash.sha256()), "resumed upload retains full-file SHA");
    Uri partial = media.create(name, "audio/wav", "Range-resume");
    try (OutputStream out = c.getContentResolver().openOutputStream(partial, "wt")) {
      out.write(first);
    }
    JSONObject down =
        new JSONObject()
            .put("remote", remote)
            .put("groups", new JSONArray(List.of("Range-resume")))
            .put("uri", partial.toString());
    store.enqueue("download", remote.getString("id"), api.origin, down);
    // Avoid the local-hash reuse shortcut: the persisted partial URI must be resumed.
    store.getWritableDatabase().execSQL("UPDATE assets SET hash='' WHERE id=?", new Object[] {id});
    new TransferEngine(c).runQueue(store, false);
    JSONObject downloaded =
        store
            .query(
                "SELECT * FROM tasks WHERE type='download' AND asset=? ORDER BY updated DESC LIMIT"
                    + " 1",
                remote.getString("id"))
            .get(0);
    check(
        downloaded.getString("state").equals("done"),
        "Range download resumes existing 4MiB MediaStore pending file");
    JSONObject result = new JSONObject(downloaded.getString("payload"));
    check(
        result.getString("uri").equals(partial.toString()),
        "resumed download publishes the original pending URI");
    try (InputStream in = c.getContentResolver().openInputStream(partial)) {
      check(Core.hash(in).sha256().equals(hash.sha256()), "resumed download SHA is verified");
    }
    // A persisted local_id must not bypass validation after another app changes bytes.
    try (OutputStream out = c.getContentResolver().openOutputStream(partial, "wt")) {
      out.write(new byte[] {9, 8, 7});
    }
    boolean stopped = false;
    try {
      new TransferEngine(c).download(store, media, api, downloaded, result);
    } catch (IOException conflict) {
      stopped = true;
    }
    check(stopped, "download retry detects externally changed local_id content");
  }

  private void allPages(Context c, Store store) throws Exception {
    Media media = new Media(c, store);
    String prefix = "all-pages-" + UUID.randomUUID() + "-";
    Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
    bitmap.eraseColor(Color.rgb(45, 85, 170));
    for (int i = 0; i < 78; i++) {
      Uri uri = media.create(prefix + i + ".png", "image/png", "未分组");
      try (OutputStream out = c.getContentResolver().openOutputStream(uri, "wt")) {
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
      }
      media.publish(uri);
    }
    bitmap.recycle();
    media.scan();
    String server = Core.origin(args.getString("origin"));
    c.getSharedPreferences("settings", 0).edit().putString("origin", server).commit();
    android.app.Activity activity =
        startActivitySync(
            new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    // Exercise the shipping UI handler and its confirmation; no production test hook is exported.
    long ready = System.currentTimeMillis() + 10000;
    java.lang.reflect.Field busy = MainActivity.class.getDeclaredField("busy");
    busy.setAccessible(true);
    while (System.currentTimeMillis() < ready && busy.getBoolean(activity)) Thread.sleep(100);
    java.lang.reflect.Method method = MainActivity.class.getDeclaredMethod("sync", boolean.class);
    method.setAccessible(true);
    runOnMainSync(
        () -> {
          try {
            method.invoke(activity, true);
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
        });
    android.view.accessibility.AccessibilityNodeInfo node = null;
    long deadline = System.currentTimeMillis() + 10000;
    while (System.currentTimeMillis() < deadline) {
      android.view.accessibility.AccessibilityNodeInfo root =
          getUiAutomation().getRootInActiveWindow();
      if (root != null) {
        List<android.view.accessibility.AccessibilityNodeInfo> buttons =
            root.findAccessibilityNodeInfosByText("开始");
        if (!buttons.isEmpty()) {
          node = buttons.get(0);
          break;
        }
      }
      Thread.sleep(100);
    }
    check(node != null, "full-library upload displays explicit confirmation");
    node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK);
    deadline = System.currentTimeMillis() + 30000;
    long count = 0;
    while (System.currentTimeMillis() < deadline) {
      count =
          store
              .query(
                  "SELECT COUNT(DISTINCT t.asset) AS n FROM tasks t JOIN assets a ON a.id=t.asset"
                      + " WHERE t.type='upload' AND t.origin=? AND a.name LIKE ?",
                  server,
                  prefix + "%")
              .get(0)
              .getLong("n");
      if (count == 78) break;
      Thread.sleep(100);
    }
    check(count == 78, "full-library planner persists all 78 assets across page boundary");
    store
        .getWritableDatabase()
        .execSQL("UPDATE tasks SET state='paused' WHERE state IN ('queued','running')");
    c.getSystemService(android.app.job.JobScheduler.class).cancel(TransferService.JOB);
    c.getSystemService(android.app.job.JobScheduler.class).cancel(TransferService.JOB + 1);
    runOnMainSync(activity::finish);
  }

  private void permissionProbe() {
    Bundle result = new Bundle();
    try (Store store = new Store(getTargetContext())) {
      Media media = new Media(getTargetContext(), store);
      media.scan();
      long actual =
          store
              .query("SELECT COUNT(*) AS n FROM assets WHERE name LIKE 'foreign-%' AND available=1")
              .get(0)
              .getLong("n");
      long expected = Long.parseLong(args.getString("probe"));
      check(
          actual == expected,
          "permission-gated foreign media count " + actual + " matches " + expected);
      result.putString("stream", "PASS: " + media.access() + "\n");
      finish(-1, result);
    } catch (Exception e) {
      result.putString("stream", "FAIL: " + e.getMessage() + "\n");
      finish(1, result);
    }
  }
}
