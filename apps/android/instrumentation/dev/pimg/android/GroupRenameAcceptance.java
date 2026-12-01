package dev.pimg.android;

import android.app.*;
import android.content.*;
import android.database.Cursor;
import android.graphics.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.view.accessibility.AccessibilityNodeInfo;
import java.io.*;
import java.util.*;
import org.json.*;

public final class GroupRenameAcceptance extends Instrumentation {
  private Context c;
  private Store store;
  private Media media;
  private Bundle args;
  private int checks;

  @Override
  public void onCreate(Bundle b) {
    args = b;
    start();
  }

  private void check(boolean ok, String label) throws Exception {
    if (!ok) throw new IOException(label);
    checks++;
    Bundle b = new Bundle();
    b.putString("stream", "PASS: " + label + "\n");
    sendStatus(0, b);
  }

  private String name() {
    return "Rename-" + UUID.randomUUID().toString().substring(0, 8);
  }

  private JSONObject metadata(String value) throws Exception {
    try (Cursor r =
        c.getContentResolver()
            .query(
                Uri.parse(value),
                new String[] {"relative_path", "_display_name"},
                null,
                null,
                null)) {
      if (r == null || !r.moveToFirst()) throw new IOException("missing fixture");
      return new JSONObject().put("path", r.getString(0)).put("name", r.getString(1));
    }
  }

  private String hash(String value) throws Exception {
    try (InputStream in = c.getContentResolver().openInputStream(Uri.parse(value))) {
      return Core.hash(in).sha256();
    }
  }

  private String fixture(String group, boolean audio) throws Exception {
    String id = UUID.randomUUID().toString(),
        mime = audio ? "audio/wav" : "image/png",
        filename = "rename-" + id + (audio ? ".wav" : ".png");
    Uri uri = media.create(filename, mime, group);
    try (OutputStream out = c.getContentResolver().openOutputStream(uri, "wt")) {
      if (audio) {
        try (InputStream in = new FileInputStream(args.getString("fixtures") + "/tone.wav")) {
          in.transferTo(out);
        }
      } else {
        Bitmap b = Bitmap.createBitmap(20, 12, Bitmap.Config.ARGB_8888);
        b.eraseColor(Color.rgb(20, 120, 180));
        b.compress(Bitmap.CompressFormat.PNG, 100, out);
        b.recycle();
      }
    }
    media.publish(uri);
    String h = hash(uri.toString());
    long size;
    try (android.content.res.AssetFileDescriptor fd =
        c.getContentResolver().openAssetFileDescriptor(uri, "r")) {
      size = fd.getLength();
    }
    store
        .getWritableDatabase()
        .execSQL(
            "INSERT INTO assets(id,uri,name,mime,size,hash,tags) VALUES (?,?,?,?,?,?,?)",
            new Object[] {id, uri.toString(), filename, mime, size, h, "[\"shared\"]"});
    store
        .getWritableDatabase()
        .execSQL("INSERT OR IGNORE INTO groups_table VALUES (?)", new Object[] {group});
    store
        .getWritableDatabase()
        .execSQL(
            "INSERT INTO copies(asset,group_name,uri,state,content_hash,managed) VALUES"
                + " (?,?,?,'ready',?,1)",
            new Object[] {id, group, uri.toString(), h});
    return id;
  }

  private JSONObject row(String id, String group) throws Exception {
    return store.query("SELECT * FROM copies WHERE asset=? AND group_name=?", id, group).get(0);
  }

  private JSONObject queue(String from, String to) throws Exception {
    GroupRename.enqueue(store, from, to);
    return store.query("SELECT * FROM tasks WHERE type='rename' AND state!='done'").get(0);
  }

  private void run(JSONObject task, JSONObject payload) throws Exception {
    store
        .getWritableDatabase()
        .execSQL(
            "UPDATE tasks SET state='running' WHERE id=?", new Object[] {task.getString("id")});
    new GroupRename(c, store).run(task, payload);
    store.task(task.getString("id"), "done", payload, "");
  }

  private boolean fail(JSONObject task, JSONObject payload) throws Exception {
    try {
      run(task, payload);
      return false;
    } catch (Exception e) {
      store.task(task.getString("id"), "failed", payload, TransferEngine.friendly(e));
      return true;
    }
  }

  private void alter(String uri) throws Exception {
    try (OutputStream out = c.getContentResolver().openOutputStream(Uri.parse(uri), "wt")) {
      out.write("outside edit".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
  }

  private void restore(String from, String to) throws Exception {
    try (InputStream in = c.getContentResolver().openInputStream(Uri.parse(from));
        OutputStream out = c.getContentResolver().openOutputStream(Uri.parse(to), "wt")) {
      in.transferTo(out);
    }
  }

  private File dir(String root, String group) {
    return new File(Environment.getExternalStorageDirectory(), root + "/Pimg/" + group);
  }

  private void checkpoint(JSONObject task, JSONObject payload) throws Exception {
    String key = task.getString("id"),
        old = payload.getString("group"),
        target = payload.getString("target");
    List<JSONObject> rows =
        store.query(
            "SELECT c.*,a.mime FROM copies c JOIN assets a ON a.id=c.asset WHERE group_name=? ORDER"
                + " BY c.asset",
            old);
    JSONObject dirs = new JSONObject();
    for (JSONObject r : rows) {
      String kind = GroupRename.root(r.getString("mime"));
      if (!dirs.optBoolean(kind)) {
        if (!dir(kind, target).mkdir()) throw new IOException("fixture target exists");
        dirs.put(kind, true);
      }
      store
          .getWritableDatabase()
          .execSQL(
              "INSERT INTO rename_items(task,asset,uri,hash,mime,display_name,volume_version)"
                  + " VALUES (?,?,?,?,?,?,?)",
              new Object[] {
                key,
                r.getString("asset"),
                r.getString("uri"),
                r.getString("content_hash"),
                r.getString("mime"),
                metadata(r.getString("uri")).getString("name"),
                MediaStore.getVersion(c, MediaStore.VOLUME_EXTERNAL_PRIMARY)
              });
    }
    payload.put("snapshot", true).put("count", rows.size()).put("dirs", dirs).put("moving", true);
    store.task(key, "failed", payload, "synthetic partial-move checkpoint");
    JSONObject first = rows.get(0);
    ContentValues v = new ContentValues();
    v.put(
        MediaStore.MediaColumns.RELATIVE_PATH,
        GroupRename.root(first.getString("mime")) + "/Pimg/" + target + "/");
    c.getContentResolver().update(Uri.parse(first.getString("uri")), v, null, null);
  }

  private void click(String label) throws Exception {
    long deadline = System.currentTimeMillis() + 8000;
    while (System.currentTimeMillis() < deadline) {
      AccessibilityNodeInfo root = getUiAutomation().getRootInActiveWindow();
      if (root != null)
        for (AccessibilityNodeInfo n : root.findAccessibilityNodeInfosByText(label)) {
          AccessibilityNodeInfo a = n;
          for (int i = 0; a != null && i < 3; i++, a = a.getParent())
            if (a.isClickable() && a.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return;
          Rect r = new Rect();
          n.getBoundsInScreen(r);
          if (n.isVisibleToUser() && !r.isEmpty()) {
            long now = SystemClock.uptimeMillis();
            android.view.MotionEvent
                down = android.view.MotionEvent.obtain(now, now, 0, r.centerX(), r.centerY(), 0),
                up = android.view.MotionEvent.obtain(now, now + 50, 1, r.centerX(), r.centerY(), 0);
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
    throw new IOException("missing visible action " + label);
  }

  private AccessibilityNodeInfo editable(AccessibilityNodeInfo node) {
    if (node == null) return null;
    if (node.isEditable()) return node;
    for (int i = 0; i < node.getChildCount(); i++) {
      AccessibilityNodeInfo found = editable(node.getChild(i));
      if (found != null) return found;
    }
    return null;
  }

  private void screen(String file, String label) throws Exception {
    long end = System.currentTimeMillis() + 5000;
    while (System.currentTimeMillis() < end) {
      AccessibilityNodeInfo root = getUiAutomation().getRootInActiveWindow();
      if (root != null && !root.findAccessibilityNodeInfosByText(label).isEmpty()) {
        waitForIdleSync();
        Thread.sleep(250);
        Bitmap b = getUiAutomation().takeScreenshot();
        if (b != null) {
          try (OutputStream out =
              new FileOutputStream(new File(c.getExternalFilesDir(null), file))) {
            b.compress(Bitmap.CompressFormat.PNG, 100, out);
          }
          b.recycle();
          return;
        }
      }
      Thread.sleep(80);
    }
    throw new IOException("screen not ready " + label);
  }

  @Override
  public void onStart() {
    Bundle result = new Bundle();
    c = getTargetContext();
    try (Store db = new Store(c)) {
      store = db;
      media = new Media(c, store);
      if (args.containsKey("permission")) {
        permission();
        result.putString("stream", "PASS rename permission " + args.getString("permission") + "\n");
        finish(-1, result);
        return;
      }
      migration();
      ui();
      receiptRegression();
      String old = name(),
          target = name(),
          one = fixture(old, false),
          two = fixture(old, false),
          audio = fixture(old, true);
      media.copy(one, "Keep-Other");
      String uri = store.asset(one).getString("uri"),
          h = hash(uri),
          kept = row(one, "Keep-Other").getString("uri");
      media.scan();
      JSONObject foreign =
          store.query("SELECT * FROM assets WHERE name='rename-foreign.png'").get(0);
      String foreignId = foreign.getString("id"),
          original = foreign.getString("uri"),
          originalPath = metadata(original).getString("path"),
          originalHash = hash(original);
      media.copy(foreignId, old);
      JSONObject task = queue(old, target), payload = new JSONObject(task.getString("payload"));
      run(task, payload);
      check(
          metadata(uri).getString("path").equals("Pictures/Pimg/" + target + "/")
              && metadata(store.asset(audio).getString("uri"))
                  .getString("path")
                  .equals("Music/Pimg/" + target + "/"),
          "multi-media group moves actual image and audio directories");
      check(
          store.groups(one).containsAll(List.of(target, "Keep-Other"))
              && !store.groups(one).contains(old)
              && store.groups(two).equals(List.of(target)),
          "multiple assets rename one membership and retain other groups");
      check(
          store.asset(one).getString("uri").equals(uri)
              && hash(uri).equals(h)
              && store.asset(one).getString("tags").equals("[\"shared\"]"),
          "logical ID representative URI original bytes and tags remain unchanged");
      check(
          metadata(kept).getString("path").equals("Pictures/Pimg/Keep-Other/")
              && hash(kept).equals(h),
          "other group real file is untouched");
      check(
          metadata(original).getString("path").equals(originalPath)
              && hash(original).equals(originalHash)
              && store.groups(foreignId).contains(target),
          "source album original stays in place while its managed copy renames");
      run(task, payload);
      check(
          store.query("SELECT asset FROM rename_items WHERE task=?", task.getString("id")).isEmpty()
              && hash(uri).equals(h),
          "completed receipt replay is idempotent and per-file journal is retired");
      boolean refused = false;
      try {
        queue(target, "Keep-Other");
      } catch (Exception e) {
        refused = true;
      }
      check(refused, "existing destination group is rejected without merging");
      refused = false;
      try {
        queue(target, target.toUpperCase(java.util.Locale.ROOT));
      } catch (Exception e) {
        refused = true;
      }
      check(refused, "case-normalized destination collision is rejected");
      String album =
          store
              .query("SELECT group_name FROM copies WHERE asset=? AND managed=0", foreignId)
              .get(0)
              .getString("group_name");
      refused = false;
      try {
        queue(album, name());
      } catch (Exception e) {
        refused = true;
      }
      check(
          refused && hash(original).equals(originalHash), "system album source cannot be renamed");

      old = name();
      target = name();
      one = fixture(old, false);
      File occupied = dir("Pictures", target);
      check(occupied.mkdir(), "fixture creates existing empty destination directory");
      task = queue(old, target);
      payload = new JSONObject(task.getString("payload"));
      check(
          fail(task, payload) && occupied.isDirectory() && store.groups(one).equals(List.of(old)),
          "even empty existing physical directory is refused and preserved");
      GroupRename.cancel(store, task.getString("id"));
      media.copy(one, "After-Cancel");
      check(
          store.groups(one).contains("After-Cancel"),
          "cancel before movement unlocks normal local management");

      old = name();
      target = name();
      one = fixture(old, false);
      media.copy(one, "Safe-Version");
      uri = store.asset(one).getString("uri");
      kept = row(one, "Safe-Version").getString("uri");
      task = queue(old, target);
      payload = new JSONObject(task.getString("payload"));
      alter(uri);
      check(
          fail(task, payload)
              && !dir("Pictures", target).exists()
              && store.groups(one).contains(old),
          "external source edits stop before reserving or moving files");
      restore(kept, uri);
      run(task, payload);
      check(
          store.groups(one).contains(target) && hash(uri).equals(hash(kept)),
          "matching restored content can resume safely after preflight conflict");

      old = name();
      target = name();
      one = fixture(old, false);
      two = fixture(old, false);
      media.copy(one, "Partial-Keep");
      media.copy(two, "Partial-Keep");
      task = queue(old, target);
      payload = new JSONObject(task.getString("payload"));
      checkpoint(task, payload);
      List<JSONObject> snapshots =
          store.query(
              "SELECT * FROM rename_items WHERE task=? ORDER BY asset", task.getString("id"));
      JSONObject first = snapshots.get(0), second = snapshots.get(1);
      String moved = first.getString("uri"),
          backup = row(first.getString("asset"), "Partial-Keep").getString("uri");
      check(
          metadata(moved).getString("path").contains(target)
              && metadata(second.getString("uri")).getString("path").contains(old)
              && store.groups(one).contains(old),
          "partial-move checkpoint retains old logical name until all files finish");
      refused = false;
      try {
        GroupRename.cancel(store, task.getString("id"));
      } catch (Exception e) {
        refused = true;
      }
      check(refused, "partially moved operation cannot be canceled by discarding journal");
      alter(moved);
      check(
          fail(task, payload) && metadata(second.getString("uri")).getString("path").contains(old),
          "external edit of an already moved file stops remaining movement");
      restore(backup, moved);
      run(task, payload);
      check(
          store.groups(one).contains(target) && store.groups(two).contains(target),
          "reentry recognizes moved URI and finishes remaining files");

      old = name();
      target = name();
      one = fixture(old, false);
      task = queue(old, target);
      payload = new JSONObject(task.getString("payload"));
      store
          .getWritableDatabase()
          .execSQL(
              "CREATE TEMP TRIGGER reject_rename BEFORE UPDATE OF payload ON tasks WHEN"
                  + " NEW.type='rename' AND NEW.state='running' AND"
                  + " json_extract(NEW.payload,'$.finished')=1 BEGIN SELECT RAISE(ABORT,'synthetic"
                  + " commit failure'); END");
      check(
          fail(task, payload)
              && !payload.optBoolean("finished")
              && store.groups(one).equals(List.of(old)),
          "SQLite failure after file movement does not publish a false finished receipt");
      store.getWritableDatabase().execSQL("DROP TRIGGER reject_rename");
      run(task, payload);
      check(
          store.groups(one).equals(List.of(target)),
          "retry commits metadata after a prior SQLite failure");

      old = name();
      target = name();
      one = fixture(old, false);
      for (String type : List.of("copy", "remove", "upload", "download")) {
        store.enqueue(type, one, "https://127.0.0.1:19543", new JSONObject().put("group", old));
        refused = false;
        try {
          queue(old, target);
        } catch (Exception e) {
          refused = true;
        }
        check(refused, "unfinished " + type + " blocks rename enqueue");
        store.getWritableDatabase().execSQL("UPDATE tasks SET state='done' WHERE state!='done'");
      }
      task = queue(old, target);
      payload = new JSONObject(task.getString("payload"));
      int rejected = 0;
      for (String type : List.of("copy", "remove", "upload", "download")) {
        try {
          store.enqueue(type, one, "https://127.0.0.1:19543", new JSONObject().put("group", old));
        } catch (Exception e) {
          rejected++;
        }
      }
      check(rejected == 4, "pending rename freezes all local mutations and transfers");
      rejected = 0;
      try {
        media.copy(one, "Blocked");
      } catch (Exception e) {
        rejected++;
      }
      Api api = new Api(c, "https://127.0.0.1:19543");
      try {
        new TransferEngine(c).upload(store, media, api, task, new JSONObject());
      } catch (Exception e) {
        rejected++;
      }
      try {
        new TransferEngine(c).download(store, media, api, task, new JSONObject());
      } catch (Exception e) {
        rejected++;
      }
      try {
        new GroupRemoval(c, store).run(task, new JSONObject());
      } catch (Exception e) {
        rejected++;
      }
      check(rejected == 4, "direct copy remove upload download paths respect rename guard");
      GroupRename.cancel(store, task.getString("id"));
      store.task(task.getString("id"), "failed", payload, "late result");
      check(
          store
              .query("SELECT state,error FROM tasks WHERE id=?", task.getString("id"))
              .get(0)
              .getString("error")
              .startsWith("用户取消"),
          "late worker cannot revive or relabel canceled rename");
      task = queue(old, target);
      payload = new JSONObject(task.getString("payload"));
      run(task, payload);
      check(
          store.groups(one).equals(List.of(target)),
          "new rename completes after safe cancellation without locking library");

      old = name();
      target = name();
      for (int i = 0; i < 75; i++) fixture(old, false);
      task = queue(old, target);
      payload = new JSONObject(task.getString("payload"));
      run(task, payload);
      check(
          store
                  .query("SELECT COUNT(*) AS n FROM copies WHERE group_name=?", target)
                  .get(0)
                  .getLong("n")
              == 75,
          "75-file group snapshot and movement cross bounded page boundary");
      result.putString("stream", "PASS " + checks + " local group rename assertions\n");
      finish(-1, result);
    } catch (Throwable e) {
      try {
        Bitmap b = getUiAutomation().takeScreenshot();
        if (b != null) {
          try (OutputStream out =
              new FileOutputStream(new File(c.getExternalFilesDir(null), "rename-failure.png"))) {
            b.compress(Bitmap.CompressFormat.PNG, 100, out);
          }
          b.recycle();
        }
      } catch (Exception ignored) {
      }
      result.putString(
          "stream", "FAIL " + e.getClass().getSimpleName() + ": " + e.getMessage() + "\n");
      finish(1, result);
    }
  }

  private void migration() throws Exception {
    String name = "pimg-rename-migration-test.db";
    try (android.database.sqlite.SQLiteDatabase db = c.openOrCreateDatabase(name, 0, null)) {
      db.execSQL(
          "CREATE TABLE copies(asset TEXT,group_name TEXT,uri TEXT,state TEXT,content_hash"
              + " TEXT,managed INTEGER)");
      db.execSQL(
          "INSERT INTO copies VALUES"
              + " ('original-id','original-group','content:original','ready','original-hash',1)");
      db.execSQL("CREATE TABLE assets(id TEXT PRIMARY KEY,tags TEXT)");
      store.onUpgrade(db, 4, 10);
      try (Cursor row =
              db.rawQuery("SELECT asset,group_name,content_hash,managed FROM copies", null);
          Cursor table =
              db.rawQuery("SELECT name FROM sqlite_master WHERE name='rename_items'", null)) {
        row.moveToFirst();
        check(
            row.getString(0).equals("original-id")
                && row.getString(1).equals("original-group")
                && row.getString(2).equals("original-hash")
                && row.getInt(3) == 1
                && table.moveToFirst(),
            "schema4 to schema10 adds rename journal without changing existing membership or hash");
      }
    } finally {
      c.deleteDatabase(name);
    }
  }

  private void receiptRegression() throws Exception {
    String group = name(), id = fixture(group, false);
    media.copy(id, "Receipt-Keep");
    String target = row(id, group).getString("uri"),
        retained = row(id, "Receipt-Keep").getString("uri");
    GroupRemoval.enqueue(store, id, group);
    JSONObject
        task =
            store
                .query("SELECT * FROM tasks WHERE asset=? AND type='remove' AND state!='done'", id)
                .get(0),
        payload = new JSONObject(task.getString("payload"));
    String key = task.getString("id");
    store
        .getWritableDatabase()
        .execSQL(
            "CREATE TEMP TRIGGER reject_removal_receipt BEFORE UPDATE OF payload ON tasks WHEN"
                + " NEW.type='remove' AND NEW.state='running' AND"
                + " json_extract(NEW.payload,'$.finished')=1 BEGIN SELECT RAISE(ABORT,'synthetic"
                + " receipt failure'); END");
    store
        .getWritableDatabase()
        .execSQL("UPDATE tasks SET state='running' WHERE id=?", new Object[] {key});
    boolean threw = false;
    try {
      new GroupRemovalBeforeReceiptFix(c, store).run(task, payload);
    } catch (Exception e) {
      threw = true;
      store.task(key, "failed", payload, "synthetic old completion failure");
    }
    check(
        threw
            && payload.optBoolean("finished")
            && store.groups(id).contains(group)
            && store.asset(id).getString("uri").equals(target),
        "0.3 known failure reproduced: rolled-back membership retains a falsely finished receipt");
    new GroupRemovalBeforeReceiptFix(c, store).run(task, payload);
    check(
        store.groups(id).contains(group),
        "0.3 known failure reproduced: finished receipt skips metadata recovery");
    // Correct only the synthetic old receipt, then exercise the shipping fixed implementation.
    payload.remove("finished");
    store
        .getWritableDatabase()
        .execSQL(
            "UPDATE tasks SET state='running',payload=? WHERE id=?",
            new Object[] {payload.toString(), key});
    threw = false;
    try {
      new GroupRemoval(c, store).run(task, payload);
    } catch (Exception e) {
      threw = true;
      store.task(key, "failed", payload, "synthetic fixed completion failure");
    }
    check(
        threw
            && !payload.optBoolean("finished")
            && !new JSONObject(
                    store
                        .query("SELECT payload FROM tasks WHERE id=?", key)
                        .get(0)
                        .getString("payload"))
                .optBoolean("finished"),
        "fixed removal keeps failed SQLite receipt recoverable instead of falsely finished");
    store.getWritableDatabase().execSQL("DROP TRIGGER reject_removal_receipt");
    store
        .getWritableDatabase()
        .execSQL("UPDATE tasks SET state='running' WHERE id=?", new Object[] {key});
    new GroupRemoval(c, store).run(task, payload);
    store.task(key, "done", payload, "");
    check(
        !store.groups(id).contains(group)
            && store.asset(id).getString("uri").equals(retained)
            && hash(retained).equals(row(id, "Receipt-Keep").getString("content_hash")),
        "fixed removal retries committed metadata while preserving surviving bytes");
  }

  private void ui() throws Exception {
    String old = "AAA-Rename-UI", target = "AAA-已改名";
    String id = fixture(old, false);
    Activity a =
        startActivitySync(
            new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    Thread.sleep(500);
    click("全部分组");
    click(old);
    click("图库操作");
    click("分组改名");
    screen("rename-select.png", old);
    click(old);
    AccessibilityNodeInfo input = editable(getUiAutomation().getRootInActiveWindow());
    long end = System.currentTimeMillis() + 5000;
    while (input == null && System.currentTimeMillis() < end) {
      Thread.sleep(100);
      input = editable(getUiAutomation().getRootInActiveWindow());
    }
    if (input == null) throw new IOException("missing rename name input");
    Bundle text = new Bundle();
    text.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, target);
    if (!input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, text))
      throw new IOException("cannot enter target name");
    screen("rename-confirm.png", "确认改名");
    click("确认改名");
    end = System.currentTimeMillis() + 20000;
    while (System.currentTimeMillis() < end && !store.groups(id).contains(target))
      Thread.sleep(100);
    check(
        store.groups(id).equals(List.of(target))
            && metadata(store.asset(id).getString("uri")).getString("path").contains(target),
        "visible rename UI and JobScheduler move the real file and commit new name");
    java.lang.reflect.Field filter = MainActivity.class.getDeclaredField("group");
    filter.setAccessible(true);
    end = System.currentTimeMillis() + 5000;
    while (System.currentTimeMillis() < end && !target.equals(filter.get(a))) Thread.sleep(50);
    check(
        target.equals(filter.get(a)),
        "active group filter follows committed new name instead of showing empty old group");
    click("图库操作");
    click("分组改名");
    screen("rename-complete.png", target);
    click("关闭");
    runOnMainSync(a::finish);
    end = System.currentTimeMillis() + 5000;
    while (System.currentTimeMillis() < end
        && !store.query("SELECT id FROM tasks WHERE state!='done'").isEmpty()) Thread.sleep(50);
  }

  private void permission() throws Exception {
    if (args.getString("permission").equals("prepare")) {
      media.scan();
      JSONObject original =
          store.query("SELECT * FROM assets WHERE name='rename-foreign.png'").get(0);
      String id = original.getString("id"), old = name(), target = name();
      media.copy(id, old);
      c.getSharedPreferences("rename-test", 0)
          .edit()
          .putString("old", old)
          .putString("target", target)
          .putString("id", id)
          .commit();
    } else {
      android.content.SharedPreferences prefs = c.getSharedPreferences("rename-test", 0);
      String old = prefs.getString("old", ""),
          target = prefs.getString("target", ""),
          id = prefs.getString("id", "");
      String uri = row(id, old).getString("uri");
      JSONObject task = queue(old, target), payload = new JSONObject(task.getString("payload"));
      check(
          fail(task, payload)
              && metadata(uri).getString("path").contains(old)
              && store.groups(id).contains(old),
          "revoked source permission prevents group movement and preserves owned copy");
      GroupRename.cancel(store, task.getString("id"));
    }
  }
}
