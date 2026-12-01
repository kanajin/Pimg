package dev.pimg.android;

import android.app.*;
import android.content.*;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.*;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.view.accessibility.AccessibilityNodeInfo;
import java.io.*;
import java.lang.reflect.*;
import java.util.*;
import org.json.*;

public final class GroupRemovalAcceptance extends Instrumentation {
  private int checks;
  private Bundle args;
  private Context context;
  private Store store;
  private Media media;

  @Override
  public void onCreate(Bundle input) {
    args = input;
    start();
  }

  private void check(boolean ok, String text) throws Exception {
    if (!ok) throw new IOException(text);
    checks++;
    Bundle b = new Bundle();
    b.putString("stream", "PASS: " + text + "\n");
    sendStatus(0, b);
  }

  private JSONObject copy(String id, String group) throws Exception {
    return store.query("SELECT * FROM copies WHERE asset=? AND group_name=?", id, group).get(0);
  }

  private String hash(String uri) throws Exception {
    try (InputStream in = context.getContentResolver().openInputStream(Uri.parse(uri))) {
      return Core.hash(in).sha256();
    }
  }

  private boolean exists(String uri) {
    try (android.content.res.AssetFileDescriptor in =
        context.getContentResolver().openAssetFileDescriptor(Uri.parse(uri), "r")) {
      return in != null;
    } catch (Exception error) {
      return false;
    }
  }

  private String fixture() throws Exception {
    Uri uri = media.create("remove-" + UUID.randomUUID() + ".png", "image/png", "Remove-A");
    Bitmap b = Bitmap.createBitmap(80, 60, Bitmap.Config.ARGB_8888);
    b.eraseColor(Color.rgb(180, 60, 130));
    try (OutputStream out = context.getContentResolver().openOutputStream(uri, "wt")) {
      b.compress(Bitmap.CompressFormat.PNG, 100, out);
    }
    b.recycle();
    media.publish(uri);
    media.scan();
    String id =
        store.query("SELECT id FROM assets WHERE uri=?", uri.toString()).get(0).getString("id");
    String h = hash(uri.toString());
    store.getWritableDatabase().execSQL("INSERT OR IGNORE INTO groups_table VALUES ('Remove-A')");
    store
        .getWritableDatabase()
        .execSQL(
            "INSERT INTO copies(asset,group_name,uri,state,content_hash,managed) VALUES"
                + " (?,'Remove-A',?,'ready',?,1)",
            new Object[] {id, uri.toString(), h});
    store
        .getWritableDatabase()
        .execSQL(
            "UPDATE assets SET hash=?,tags='[\"shared-tag\"]' WHERE id=?", new Object[] {h, id});
    return id;
  }

  private JSONObject queue(String id, String group) throws Exception {
    GroupRemoval.enqueue(store, id, group);
    return store
        .query("SELECT * FROM tasks WHERE asset=? AND type='remove' AND state!='done'", id)
        .get(0);
  }

  private void run(JSONObject task, JSONObject payload) throws Exception {
    store
        .getWritableDatabase()
        .execSQL(
            "UPDATE tasks SET state='running' WHERE id=?", new Object[] {task.getString("id")});
    new GroupRemoval(context, store).run(task, payload);
    store.task(task.getString("id"), "done", payload, "");
  }

  private boolean fail(JSONObject task, JSONObject payload) throws Exception {
    try {
      run(task, payload);
      return false;
    } catch (Exception error) {
      store.task(task.getString("id"), "failed", payload, TransferEngine.friendly(error));
      return true;
    }
  }

  private void restore(String from, String to) throws Exception {
    try (InputStream in = context.getContentResolver().openInputStream(Uri.parse(from));
        OutputStream out = context.getContentResolver().openOutputStream(Uri.parse(to), "wt")) {
      in.transferTo(out);
    }
    // MediaProvider rescans a closed write FD asynchronously; wait for the fixture's row to
    // settle before asking the production generation guard to prove an unchanged target.
    long end = android.os.SystemClock.elapsedRealtime() + 5000, stable = 0;
    String previous = "";
    while (android.os.SystemClock.elapsedRealtime() < end) {
      String current;
      try (android.database.Cursor row =
          context
              .getContentResolver()
              .query(
                  Uri.parse(to),
                  new String[] {"generation_modified", "_size", "mime_type", "date_modified"},
                  null,
                  null,
                  null)) {
        if (row == null || !row.moveToFirst()) throw new IOException("restored fixture missing");
        current =
            row.getLong(0) + ":" + row.getLong(1) + ":" + row.getString(2) + ":" + row.getLong(3);
      }
      long now = android.os.SystemClock.elapsedRealtime();
      if (current.equals(previous)) {
        if (now - stable >= 500) return;
      } else {
        previous = current;
        stable = now;
      }
      Thread.sleep(50);
    }
    throw new IOException("restored fixture MediaStore row did not settle");
  }

  private void alter(String uri) throws Exception {
    try (OutputStream out = context.getContentResolver().openOutputStream(Uri.parse(uri), "wt")) {
      out.write("external edit".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
  }

  private void prepared(JSONObject task, JSONObject payload, String retained) throws Exception {
    Uri target = Uri.parse(payload.getString("target"));
    payload
        .put("retained", retained)
        .put("version", MediaStore.getVersion(context, target.getPathSegments().get(0)));
    store.task(
        task.getString("id"), "failed", payload, "simulated interruption after durable intent");
  }

  private void click(String label) throws Exception {
    long end = System.currentTimeMillis() + 8000;
    while (System.currentTimeMillis() < end) {
      AccessibilityNodeInfo root = getUiAutomation().getRootInActiveWindow();
      if (root != null)
        for (AccessibilityNodeInfo node : root.findAccessibilityNodeInfosByText(label)) {
          AccessibilityNodeInfo target = node;
          for (int level = 0; target != null && level < 3; level++, target = target.getParent())
            if (target.isClickable() && target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
              return;
          android.graphics.Rect bounds = new android.graphics.Rect();
          node.getBoundsInScreen(bounds);
          if (node.isVisibleToUser() && !bounds.isEmpty()) {
            long now = android.os.SystemClock.uptimeMillis();
            android.view.MotionEvent down =
                android.view.MotionEvent.obtain(
                    now,
                    now,
                    android.view.MotionEvent.ACTION_DOWN,
                    bounds.centerX(),
                    bounds.centerY(),
                    0);
            android.view.MotionEvent up =
                android.view.MotionEvent.obtain(
                    now,
                    now + 50,
                    android.view.MotionEvent.ACTION_UP,
                    bounds.centerX(),
                    bounds.centerY(),
                    0);
            boolean sent =
                getUiAutomation().injectInputEvent(down, true)
                    && getUiAutomation().injectInputEvent(up, true);
            down.recycle();
            up.recycle();
            if (sent) return;
          }
        }
      Thread.sleep(80);
    }
    throw new IOException("Missing UI action: " + label);
  }

  private void screen(String name, String text) throws Exception {
    long end = System.currentTimeMillis() + 5000;
    while (System.currentTimeMillis() < end) {
      AccessibilityNodeInfo root = getUiAutomation().getRootInActiveWindow();
      if (root != null && !root.findAccessibilityNodeInfosByText(text).isEmpty()) {
        waitForIdleSync();
        Thread.sleep(150);
        Bitmap b = getUiAutomation().takeScreenshot();
        if (b != null) {
          try (OutputStream out =
              new FileOutputStream(new File(context.getExternalFilesDir(null), name))) {
            b.compress(Bitmap.CompressFormat.PNG, 100, out);
          }
          b.recycle();
          return;
        }
      }
      Thread.sleep(50);
    }
    throw new IOException("UI did not display: " + text);
  }

  @Override
  public void onStart() {
    Bundle result = new Bundle();
    context = getTargetContext();
    try (Store db = new Store(context)) {
      store = db;
      media = new Media(context, store);
      if (args.containsKey("permission")) {
        permission();
        result.putString(
            "stream", "PASS removal permission " + args.getString("permission") + "\n");
        finish(-1, result);
        return;
      }
      String id = fixture();
      media.copy(id, "Remove-B");
      String target = copy(id, "Remove-A").getString("uri"),
          other = copy(id, "Remove-B").getString("uri"),
          h = hash(target);
      JSONObject task = queue(id, "Remove-A"), payload = new JSONObject(task.getString("payload"));
      run(task, payload);
      check(
          !exists(target) && exists(other) && hash(other).equals(h),
          "remove A deletes only owned A and retains matching B bytes");
      check(
          store.groups(id).equals(List.of("Remove-B"))
              && store.asset(id).getString("uri").equals(other),
          "membership and representative URI switch to surviving B");
      check(
          store.asset(id).getString("tags").equals("[\"shared-tag\"]"),
          "shared tags and logical ID survive removal");
      run(task, payload);
      GroupRemoval.enqueue(store, id, "Remove-A");
      check(exists(other), "repeated completed removal is idempotent");
      task = queue(id, "Remove-B");
      payload = new JSONObject(task.getString("payload"));
      run(task, payload);
      JSONObject fallback = copy(id, "");
      check(
          !exists(other)
              && exists(fallback.getString("uri"))
              && hash(fallback.getString("uri")).equals(h),
          "last managed group first retains SHA verified ungrouped file");
      check(
          store.groups(id).isEmpty()
              && store.asset(id).getString("uri").equals(fallback.getString("uri")),
          "ungrouped storage is not a named group and becomes representative");
      media.scan();
      check(
          store
              .query("SELECT id FROM assets WHERE uri=?", fallback.getString("uri"))
              .get(0)
              .getString("id")
              .equals(id),
          "rescan retains one logical ID for ungrouped file");
      media.copy(id, "Remove-Again");
      check(
          store.groups(id).equals(List.of("Remove-Again")),
          "adding a group after removal still creates a real copy");

      id = fixture();
      media.copy(id, "Remove-B");
      target = copy(id, "Remove-A").getString("uri");
      other = copy(id, "Remove-B").getString("uri");
      task = queue(id, "Remove-A");
      payload = new JSONObject(task.getString("payload"));
      alter(target);
      check(
          fail(task, payload) && exists(target) && exists(other),
          "external target edits block deletion and retain both files");
      GroupRemoval.cancelUnprepared(store, task.getString("id"));
      store.task(task.getString("id"), "failed", payload, "late canceled worker result");
      check(
          store
                  .query("SELECT state FROM tasks WHERE id=?", task.getString("id"))
                  .get(0)
                  .getString("state")
                  .equals("done")
              && store
                  .query("SELECT error FROM tasks WHERE id=?", task.getString("id"))
                  .get(0)
                  .getString("error")
                  .startsWith("用户取消"),
          "late worker result cannot reopen or relabel a canceled removal");
      check(
          store.groups(id).contains("Remove-A"),
          "unprepared conflict can be canceled without changing membership");
      restore(other, target);
      task = queue(id, "Remove-A");
      payload = new JSONObject(task.getString("payload"));
      alter(other);
      check(
          fail(task, payload) && exists(target) && exists(other),
          "external surviving-copy edits block deletion");
      restore(target, other);
      run(task, payload);
      check(!exists(target) && exists(other), "restored matching versions allow explicit retry");

      id = fixture();
      media.copy(id, "Remove-B");
      target = copy(id, "Remove-A").getString("uri");
      other = copy(id, "Remove-B").getString("uri");
      task = queue(id, "Remove-A");
      payload = new JSONObject(task.getString("payload"));
      prepared(task, payload, other);
      boolean canceled = false;
      try {
        GroupRemoval.cancelUnprepared(store, task.getString("id"));
      } catch (IOException e) {
        canceled = true;
      }
      check(canceled, "durable delete intent cannot be canceled into an inconsistent state");
      context.getContentResolver().delete(Uri.parse(target), null, null);
      run(task, payload);
      check(
          store.asset(id).getString("uri").equals(other)
              && store.groups(id).equals(List.of("Remove-B")),
          "resume after delete-before-SQLite commit switches representative safely");
      run(task, payload);
      check(exists(other), "replayed crash-recovery receipt never deletes survivor");

      id = fixture();
      media.copy(id, "Remove-B");
      target = copy(id, "Remove-A").getString("uri");
      other = copy(id, "Remove-B").getString("uri");
      task = queue(id, "Remove-A");
      payload = new JSONObject(task.getString("payload"));
      prepared(task, payload, other);
      alter(target);
      check(
          fail(task, payload) && exists(target) && exists(other),
          "external edit after durable intent remains a recoverable conflict");
      restore(other, target);
      run(task, payload);
      check(
          !exists(target) && exists(other),
          "prepared intent resumes only after target hash matches again");

      id = fixture();
      media.copy(id, "Remove-B");
      target = copy(id, "Remove-A").getString("uri");
      other = copy(id, "Remove-B").getString("uri");
      task = queue(id, "Remove-A");
      payload = new JSONObject(task.getString("payload"));
      context.getContentResolver().delete(Uri.parse(target), null, null);
      check(
          fail(task, payload) && store.groups(id).contains("Remove-A") && exists(other),
          "missing target before intent does not falsely report removal");
      GroupRemoval.cancelUnprepared(store, task.getString("id"));

      id = fixture();
      task = queue(id, "Remove-A");
      payload = new JSONObject(task.getString("payload"));
      Thread.currentThread().interrupt();
      boolean stopped = fail(task, payload);
      Thread.interrupted();
      check(
          stopped && exists(copy(id, "Remove-A").getString("uri")),
          "interrupted worker stops before deleting and retains task");
      run(task, payload);
      check(
          store.groups(id).isEmpty() && exists(store.asset(id).getString("uri")),
          "interrupted last-group removal resumes to verified ungrouped file");

      id = fixture();
      store.enqueue("upload", id, "https://127.0.0.1:19543", new JSONObject());
      boolean blocked = false;
      try {
        queue(id, "Remove-A");
      } catch (Exception e) {
        blocked = true;
      }
      check(blocked, "unfinished upload blocks local removal before intent");
      store
          .getWritableDatabase()
          .execSQL("UPDATE tasks SET state='done' WHERE asset=?", new Object[] {id});
      store.enqueue("download", "synthetic-remote", "https://127.0.0.1:19543", new JSONObject());
      blocked = false;
      try {
        queue(id, "Remove-A");
      } catch (Exception e) {
        blocked = true;
      }
      check(blocked, "unfinished download blocks removal even before local hash match is known");
      store
          .getWritableDatabase()
          .execSQL("UPDATE tasks SET state='done' WHERE asset='synthetic-remote'");
      task = queue(id, "Remove-A");
      payload = new JSONObject(task.getString("payload"));
      int rejected = 0;
      for (String type : List.of("copy", "upload", "download")) {
        try {
          store.enqueue(
              type,
              type.equals("download") ? "other-remote" : id,
              "https://127.0.0.1:19543",
              new JSONObject().put("group", "later"));
        } catch (Exception e) {
          rejected++;
        }
      }
      check(rejected == 3, "pending removal blocks competing copy upload and download enqueue");
      blocked = false;
      try {
        media.copy(id, "Later");
      } catch (Exception e) {
        blocked = true;
      }
      check(blocked, "direct copy path also respects persistent removal guard");
      Api api = new Api(context, "https://127.0.0.1:19543");
      rejected = 0;
      try {
        new TransferEngine(context).upload(store, media, api, task, new JSONObject());
      } catch (IOException e) {
        rejected++;
      }
      try {
        new TransferEngine(context).download(store, media, api, task, new JSONObject());
      } catch (IOException e) {
        rejected++;
      }
      check(rejected == 2, "direct upload and download stop before network on pending removal");
      GroupRemoval.cancelUnprepared(store, task.getString("id"));

      sourceProtection();
      migration();
      generationGuard();
      ui();
      result.putString("stream", "PASS " + checks + " local group removal assertions\n");
      finish(-1, result);
    } catch (Throwable error) {
      try {
        screen("removal-failure.png", "");
      } catch (Exception ignored) {
      }
      result.putString(
          "stream", "FAIL " + error.getClass().getSimpleName() + ": " + error.getMessage() + "\n");
      finish(1, result);
    }
  }

  private void sourceProtection() throws Exception {
    media.scan();
    JSONObject foreign =
        store.query("SELECT * FROM assets WHERE name='preview-foreign.png'").get(0);
    String id = foreign.getString("id"),
        uri = foreign.getString("uri"),
        group = store.groups(id).get(0),
        h = hash(uri);
    boolean blocked = false;
    try {
      queue(id, group);
    } catch (Exception e) {
      blocked = true;
    }
    check(
        blocked && hash(uri).equals(h),
        "original system album membership is read-only and bytes remain unchanged");
    media.copy(id, "Remove-Foreign-Copy");
    JSONObject t = queue(id, "Remove-Foreign-Copy"), p = new JSONObject(t.getString("payload"));
    run(t, p);
    check(
        store.groups(id).equals(List.of(group))
            && hash(uri).equals(h)
            && exists(copy(id, "").getString("uri")),
        "last managed copy removal preserves protected source album and ungrouped safety file");
    // A forged/stale ownership bit alone never authorizes deleting foreign media.
    store
        .getWritableDatabase()
        .execSQL(
            "UPDATE copies SET managed=1,content_hash=? WHERE asset=? AND group_name=?",
            new Object[] {h, id, group});
    t = queue(id, group);
    p = new JSONObject(t.getString("payload"));
    check(
        fail(t, p) && hash(uri).equals(h),
        "platform owner and original path checks reject a falsely marked source");
    GroupRemoval.cancelUnprepared(store, t.getString("id"));
    store
        .getWritableDatabase()
        .execSQL(
            "UPDATE copies SET managed=0,content_hash='' WHERE asset=? AND group_name=?",
            new Object[] {id, group});
  }

  private void migration() throws Exception {
    String name = "pimg-removal-migration-test.db";
    try (SQLiteDatabase db = context.openOrCreateDatabase(name, 0, null)) {
      db.execSQL(
          "CREATE TABLE copies(asset TEXT,group_name TEXT,uri TEXT,state TEXT,content_hash TEXT)");
      db.execSQL(
          "INSERT INTO copies VALUES"
              + " ('a','source','uri:1','ready',''),('b','copy','uri:2','ready','hash'),('c','pending','uri:3','pending','')");
      db.execSQL("CREATE TABLE assets(id TEXT PRIMARY KEY,tags TEXT)");
      store.onUpgrade(db, 3, 10);
      try (android.database.Cursor c =
          db.rawQuery("SELECT SUM(managed),COUNT(*) FROM copies", null)) {
        c.moveToFirst();
        check(
            c.getInt(0) == 2 && c.getInt(1) == 3,
            "schema3 migration preserves source read-only and identifies legacy candidates");
      }
    } finally {
      context.deleteDatabase(name);
    }
  }

  private void generationGuard() throws Exception {
    String id = fixture(), value = copy(id, "Remove-A").getString("uri");
    Uri uri = Uri.parse(value);
    long generation, size;
    try (android.database.Cursor c =
        context
            .getContentResolver()
            .query(uri, new String[] {"generation_modified", "_size"}, null, null, null)) {
      c.moveToFirst();
      generation = c.getLong(0);
      size = c.getLong(1);
    }
    ContentValues changed = new ContentValues();
    changed.put(
        MediaStore.MediaColumns.DISPLAY_NAME, "generation-changed-" + UUID.randomUUID() + ".png");
    context.getContentResolver().update(uri, changed, null, null);
    String expected = hash(value);
    int removed;
    try {
      removed =
          context
              .getContentResolver()
              .delete(
                  uri,
                  "generation_modified=? AND _size=? AND is_pending=0",
                  new String[] {Long.toString(generation), Long.toString(size)});
    } catch (SecurityException denied) {
      removed = 0;
    }
    check(
        removed == 0 && exists(value) && hash(value).equals(expected),
        "MediaStore conditional delete rejects a stale generation and preserves file");
  }

  private void ui() throws Exception {
    String id = fixture();
    media.copy(id, "Remove-UI-B");
    Activity activity =
        startActivitySync(
            new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    Field editing = MainActivity.class.getDeclaredField("editing");
    editing.setAccessible(true);
    Method detail = MainActivity.class.getDeclaredMethod("detail", JSONObject.class);
    detail.setAccessible(true);
    Method manage = MainActivity.class.getDeclaredMethod("manageGroups");
    manage.setAccessible(true);
    JSONObject item = store.asset(id);
    Thread.sleep(500);
    runOnMainSync(
        () -> {
          try {
            detail.invoke(activity, item);
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
        });
    click("管理当前素材分组");
    screen("group-memberships.png", "Remove-A");
    check(true, "management UI displays actual local memberships");
    click("Remove-A");
    screen("group-removal-confirmation.png", "移除此组副本");
    check(true, "UI requires explicit owned-copy removal confirmation");
    click("移除此组副本");
    long end = System.currentTimeMillis() + 15000;
    while (System.currentTimeMillis() < end && store.groups(id).contains("Remove-A"))
      Thread.sleep(100);
    check(
        store.groups(id).equals(List.of("Remove-UI-B")),
        "shipping UI and JobScheduler complete real group removal");
    runOnMainSync(
        () -> {
          try {
            detail.invoke(activity, store.asset(id));
            manage.invoke(activity);
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
        });
    screen("group-after-removal.png", "Remove-UI-B");
    click("关闭");
    JSONObject source = store.query("SELECT * FROM assets WHERE name='preview-foreign.png'").get(0);
    String sourceId = source.getString("id");
    List<String> sourceGroups = store.groups(sourceId);
    runOnMainSync(
        () -> {
          try {
            detail.invoke(activity, source);
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
        });
    click("管理当前素材分组");
    screen("group-source-protected.png", "原相册来源（只读）");
    click("原相册来源（只读）");
    check(
        store.groups(sourceId).equals(sourceGroups)
            && store
                .query(
                    "SELECT id FROM tasks WHERE type='remove' AND asset=? AND state!='done'",
                    sourceId)
                .isEmpty(),
        "protected source UI labels membership read-only and never enqueues deletion");
    runOnMainSync(activity::finish);
  }

  private void permission() throws Exception {
    if (args.getString("permission").equals("prepare")) {
      media.scan();
      JSONObject a = store.query("SELECT * FROM assets WHERE name='preview-foreign.png'").get(0);
      String id = a.getString("id");
      store
          .getWritableDatabase()
          .execSQL(
              "UPDATE assets SET uri=? WHERE id=?",
              new Object[] {
                store
                    .query("SELECT uri FROM copies WHERE asset=? AND managed=0", id)
                    .get(0)
                    .getString("uri"),
                id
              });
      media.copy(id, "Remove-Permission");
      context.getSharedPreferences("removal-test", 0).edit().putString("id", id).commit();
    } else {
      String id = context.getSharedPreferences("removal-test", 0).getString("id", "");
      String uri = copy(id, "Remove-Permission").getString("uri");
      JSONObject t = queue(id, "Remove-Permission"), p = new JSONObject(t.getString("payload"));
      check(
          fail(t, p) && exists(uri) && store.groups(id).contains("Remove-Permission"),
          "revoked source permission blocks removal and preserves owned copy");
      GroupRemoval.cancelUnprepared(store, t.getString("id"));
    }
  }
}
