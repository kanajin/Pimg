package dev.pimg.android;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import java.io.*;
import java.util.*;
import org.json.*;

/** One local group rename, with a durable per-file snapshot and no cross-system atomicity claim. */
final class GroupRename {
  private final Context context;
  private final Store store;
  private String taskId;

  GroupRename(Context context, Store store) {
    this.context = context;
    this.store = store;
  }

  static void enqueue(Store store, String source, String target) throws Exception {
    if (!store
        .query(
            "SELECT 1 FROM copies c JOIN assets a ON a.id=c.asset WHERE a.trashed=1 AND"
                + " c.group_name=? LIMIT 1",
            source)
        .isEmpty()) throw new java.io.IOException("此分组含回收素材，请先还原再改名分组，以保留原恢复位置");
    source = Core.groupName(source);
    target = Core.groupName(target);
    if (source.equals(target)) throw new IOException("名称没有变化");
    names(store, source, target);
    store.enqueue(
        "rename", source, "", new JSONObject().put("group", source).put("target", target));
  }

  private static void names(Store store, String source, String target) throws Exception {
    if (store.query("SELECT name FROM groups_table WHERE name=?", source).isEmpty())
      throw new IOException("原分组已不存在");
    if (store.query("SELECT asset FROM copies WHERE group_name=? LIMIT 1", source).isEmpty())
      throw new IOException("当前组没有受管文件，本轮不改名空组");
    if (!store.query("SELECT source FROM album_map WHERE group_name=?", source).isEmpty())
      throw new IOException("原系统相册来源不能改名，请保留手机相册目录");
    for (JSONObject row : store.query("SELECT name FROM groups_table"))
      if (Core.groupKey(row.getString("name")).equals(Core.groupKey(target)))
        throw new IOException("目标分组已经存在，不会合并或覆盖");
    if (!store
        .query(
            "SELECT asset FROM copies WHERE group_name=? AND (managed!=1 OR state!='ready' OR"
                + " content_hash='') LIMIT 1",
            source)
        .isEmpty()) throw new IOException("分组包含来源相册或未完成副本，不能整体改名");
  }

  static String root(String mime) throws IOException {
    if (mime.startsWith("image/")) return "Pictures";
    if (mime.startsWith("video/")) return "Movies";
    if (mime.startsWith("audio/")) return "Music";
    throw new IOException("仅支持已登记的图片/视频/音频目录");
  }

  private File directory(String kind, String group) throws IOException {
    File base = Environment.getExternalStorageDirectory().getCanonicalFile();
    File dir = new File(base, kind + "/Pimg/" + Core.groupName(group)).getCanonicalFile();
    if (!dir.getParentFile().equals(new File(base, kind + "/Pimg").getCanonicalFile()))
      throw new IOException("目标目录无效");
    return dir;
  }

  void run(JSONObject task, JSONObject payload) throws Exception {
    if (payload.optBoolean("finished")) return;
    taskId = task.getString("id");
    checkRunning();
    String source = Core.groupName(payload.getString("group")),
        target = Core.groupName(payload.getString("target"));
    names(store, source, target);
    if (!store
        .query("SELECT id FROM tasks WHERE id!=? AND state!='done' LIMIT 1", taskId)
        .isEmpty()) throw new IOException("其他整理/传输仍未完成，改名暂缓");
    if (!payload.optBoolean("snapshot")) {
      store.getWritableDatabase().beginTransaction();
      try {
        checkRunning();
        names(store, source, target);
        store
            .getWritableDatabase()
            .execSQL("DELETE FROM rename_items WHERE task=?", new Object[] {taskId});
        store
            .getWritableDatabase()
            .execSQL(
                "INSERT INTO rename_items(task,asset,uri,hash,mime) SELECT"
                    + " ?,c.asset,c.uri,c.content_hash,a.mime FROM copies c JOIN assets a ON"
                    + " a.id=c.asset WHERE c.group_name=?",
                new Object[] {taskId, source});
        payload
            .put("snapshot", true)
            .put(
                "count",
                store
                    .query("SELECT COUNT(*) AS n FROM rename_items WHERE task=?", taskId)
                    .get(0)
                    .getLong("n"));
        store.task(taskId, "running", payload, "");
        store.getWritableDatabase().setTransactionSuccessful();
      } finally {
        store.getWritableDatabase().endTransaction();
      }
    }
    if (store
            .query("SELECT COUNT(*) AS n FROM rename_items WHERE task=?", taskId)
            .get(0)
            .getLong("n")
        != payload.getLong("count")) throw new IOException("移动快照不完整，请保留记录，未继续移动");
    if (store
            .query("SELECT COUNT(*) AS n FROM copies WHERE group_name=?", source)
            .get(0)
            .getLong("n")
        != payload.getLong("count")) throw new IOException("原分组成员已变化，保留移动记录并停止");
    // Validate every item before reserving directories or moving the first file.
    String last = "";
    while (true) {
      List<JSONObject> batch =
          store.query(
              "SELECT * FROM rename_items WHERE task=? AND asset>? ORDER BY asset LIMIT 72",
              taskId,
              last);
      if (batch.isEmpty()) break;
      for (JSONObject item : batch) {
        checkRunning();
        last = item.getString("asset");
        verifyItem(item, source, target, payload.optBoolean("moving"));
      }
    }
    JSONObject dirs = payload.optJSONObject("dirs");
    if (dirs == null) {
      dirs = new JSONObject();
      payload.put("dirs", dirs);
    }
    for (JSONObject row :
        store.query("SELECT DISTINCT mime FROM rename_items WHERE task=?", taskId)) {
      String kind = root(row.getString("mime"));
      File dir = directory(kind, target);
      if (dirs.optBoolean(kind)) {
        if (!dir.isDirectory()) throw new IOException("已预留的目标目录已变化，保留现场并停止");
      } else {
        checkRunning();
        if (!dir.mkdir()) throw new IOException("目标实际目录已存在或无法独占创建；没有合并，请核对目录和权限后重试");
        // If process death precedes this receipt, retry refuses to adopt the existing directory.
        dirs.put(kind, true);
        store.task(taskId, "running", payload, "");
      }
    }
    if (!payload.optBoolean("moving")) {
      store.getWritableDatabase().beginTransaction();
      try {
        checkRunning();
        payload.put("moving", true);
        store.task(taskId, "running", payload, "");
        store.getWritableDatabase().setTransactionSuccessful();
      } finally {
        store.getWritableDatabase().endTransaction();
      }
    }
    last = "";
    while (true) {
      List<JSONObject> batch =
          store.query(
              "SELECT * FROM rename_items WHERE task=? AND asset>? ORDER BY asset LIMIT 72",
              taskId,
              last);
      if (batch.isEmpty()) break;
      for (JSONObject item : batch) {
        checkRunning();
        last = item.getString("asset");
        JSONObject before = verifyItem(item, source, target, true);
        String path = root(item.getString("mime")) + "/Pimg/" + target + "/";
        if (before.getString("path").equals(path)) continue;
        if (new File(
                directory(root(item.getString("mime")), target), item.getString("display_name"))
            .exists()) throw new IOException("目标出现同名文件，未覆盖；请保留现场处理冲突");
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, path);
        int changed;
        try {
          changed =
              context
                  .getContentResolver()
                  .update(
                      Uri.parse(item.getString("uri")),
                      values,
                      "generation_modified=? AND relative_path=? AND is_pending=0",
                      new String[] {before.getString("generation"), before.getString("path")});
        } catch (SecurityException denied) {
          throw new IOException("系统拒绝移动：权限或文件版本变化，已移动记录保留", denied);
        }
        if (changed != 1) throw new IOException("移动条件已变化，保留部分完成记录后重试");
        JSONObject after = verifyItem(item, source, target, true);
        if (!after.getString("path").equals(path)) throw new IOException("系统未移动到指定目录，保留记录供恢复");
      }
    }
    checkRunning();
    names(store, source, target);
    // Verify the completed snapshot again; never rename metadata over a changed/missing copy.
    last = "";
    while (true) {
      List<JSONObject> batch =
          store.query(
              "SELECT * FROM rename_items WHERE task=? AND asset>? ORDER BY asset LIMIT 72",
              taskId,
              last);
      if (batch.isEmpty()) break;
      for (JSONObject item : batch) {
        last = item.getString("asset");
        JSONObject actual = verifyItem(item, source, target, true);
        if (!actual
            .getString("path")
            .equals(root(item.getString("mime")) + "/Pimg/" + target + "/"))
          throw new IOException("仍有文件未到新目录，归属暂不改名");
      }
    }
    store.getWritableDatabase().beginTransaction();
    try {
      checkRunning();
      names(store, source, target);
      store
          .getWritableDatabase()
          .execSQL("UPDATE groups_table SET name=? WHERE name=?", new Object[] {target, source});
      store
          .getWritableDatabase()
          .execSQL(
              "UPDATE copies SET group_name=? WHERE group_name=?", new Object[] {target, source});
      JSONObject completed = new JSONObject(payload.toString()).put("finished", true);
      store.task(taskId, "running", completed, "");
      store
          .getWritableDatabase()
          .execSQL("DELETE FROM rename_items WHERE task=?", new Object[] {taskId});
      store.getWritableDatabase().setTransactionSuccessful();
    } finally {
      store.getWritableDatabase().endTransaction();
    }
    payload.put("finished", true);
  }

  private JSONObject verifyItem(JSONObject item, String source, String target, boolean allowMoved)
      throws Exception {
    return verifyItem(item, source, target, allowMoved, 2);
  }

  private JSONObject verifyItem(
      JSONObject item, String source, String target, boolean allowMoved, int remainingRetries)
      throws Exception {
    String id = item.getString("asset"),
        value = item.getString("uri"),
        hash = item.getString("hash");
    Uri uri = Uri.parse(value);
    if (!uri.getPathSegments().get(0).equals(MediaStore.VOLUME_EXTERNAL_PRIMARY))
      throw new IOException("本轮仅支持主存储受管目录，不移动其他卷");
    List<JSONObject> copy =
        store.query("SELECT * FROM copies WHERE asset=? AND group_name=?", id, source);
    if (copy.size() != 1
        || copy.get(0).getInt("managed") != 1
        || !copy.get(0).getString("uri").equals(value)
        || !copy.get(0).getString("content_hash").equals(hash))
      throw new IOException("副本归属或版本已变化，停止改名");
    JSONObject meta = metadata(uri);
    String kind = root(item.getString("mime"));
    if (!context.getPackageName().equals(meta.getString("owner"))
        || meta.getInt("pending") != 0
        || !(meta.getString("path").equals(kind + "/Pimg/" + source + "/")
            || (allowMoved && meta.getString("path").equals(kind + "/Pimg/" + target + "/"))))
      throw new IOException("文件所有者、目录或发布状态变化，原相册不能改名");
    String version = MediaStore.getVersion(context, MediaStore.VOLUME_EXTERNAL_PRIMARY);
    if (item.getString("display_name").isEmpty()) {
      item.put("display_name", meta.getString("name")).put("volume_version", version);
      store
          .getWritableDatabase()
          .execSQL(
              "UPDATE rename_items SET display_name=?,volume_version=? WHERE task=? AND asset=?",
              new Object[] {item.getString("display_name"), version, taskId, id});
    }
    if (!item.getString("display_name").equals(meta.getString("name"))
        || !item.getString("volume_version").equals(version))
      throw new IOException("文件名或系统媒体库版本已变化，保留现场");
    verify(value, hash);
    verify(store.asset(id).getString("uri"), hash);
    for (JSONObject remaining : store.query("SELECT uri,state FROM copies WHERE asset=?", id)) {
      if (!remaining.getString("state").equals("ready")) throw new IOException("素材还有未完成副本，暂不改名");
      verify(remaining.getString("uri"), hash);
    }
    JSONObject after = metadata(uri);
    if (!meta.toString().equals(after.toString())) {
      if (remainingRetries > 0) {
        // A provider scan may publish metadata after a writer closes; rehash, never waive the
        // guard.
        Thread.sleep(100);
        checkRunning();
        return verifyItem(item, source, target, allowMoved, remainingRetries - 1);
      }
      throw new IOException("核验期间文件持续变化，未继续移动，请稍后恢复");
    }
    return after;
  }

  private JSONObject metadata(Uri uri) throws Exception {
    if (!"content".equals(uri.getScheme()) || !MediaStore.AUTHORITY.equals(uri.getAuthority()))
      throw new IOException("只能移动已登记的MediaStore副本");
    try (Cursor c =
        context
            .getContentResolver()
            .query(
                uri,
                new String[] {
                  "owner_package_name",
                  "relative_path",
                  "_display_name",
                  "is_pending",
                  "generation_modified",
                  "_size"
                },
                null,
                null,
                null)) {
      if (c == null || !c.moveToFirst()) throw new IOException("文件缺失或权限不足，移动记录保留");
      return new JSONObject()
          .put("owner", c.isNull(0) ? "" : c.getString(0))
          .put("path", c.getString(1))
          .put("name", c.getString(2))
          .put("pending", c.getInt(3))
          .put("generation", c.getLong(4))
          .put("size", c.getLong(5));
    }
  }

  private void verify(String uri, String hash) throws Exception {
    try (InputStream in = new Media(context, store).logicalInput(Uri.parse(uri))) {
      if (in == null || !Core.hash(in).sha256().equals(hash))
        throw new IOException("内容已被外部修改，保留原件与部分移动记录");
    }
  }

  private void checkRunning() throws Exception {
    if (Thread.currentThread().isInterrupted()
        || store.query("SELECT id FROM tasks WHERE id=? AND state='running'", taskId).isEmpty())
      throw new InterruptedIOException("改名已暂停，恢复记录保留");
  }

  static void cancel(Store store, String id) throws Exception {
    store.getWritableDatabase().beginTransaction();
    try {
      ContentValues v = new ContentValues();
      v.put("state", "done");
      v.put("error", "用户取消：未进入文件移动；已预留空目录保留，不自动删除");
      if (store
              .getWritableDatabase()
              .update(
                  "tasks",
                  v,
                  "id=? AND type='rename' AND state IN ('queued','failed','paused') AND"
                      + " COALESCE(json_extract(payload,'$.moving'),0)=0",
                  new String[] {id})
          != 1) throw new IOException("已进入移动步骤或正在运行，不能取消；请恢复完成");
      store
          .getWritableDatabase()
          .execSQL("DELETE FROM rename_items WHERE task=?", new Object[] {id});
      store.getWritableDatabase().setTransactionSuccessful();
    } finally {
      store.getWritableDatabase().endTransaction();
    }
  }
}
