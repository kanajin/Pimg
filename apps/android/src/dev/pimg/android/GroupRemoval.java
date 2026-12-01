package dev.pimg.android;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.*;
import java.util.*;
import org.json.*;

/** Durable delete intent for one verified, app-owned group copy. */
final class GroupRemoval {
  private final Context context;
  private final Store store;
  private final Media media;
  private String activeTask;

  GroupRemoval(Context context, Store store) {
    this.context = context;
    this.store = store;
    media = new Media(context, store);
  }

  static void enqueue(Store store, String id, String group) throws Exception {
    if (!store
        .query("SELECT id FROM tasks WHERE asset=? AND type='remove' AND state!='done' LIMIT 1", id)
        .isEmpty()) throw new IOException("已有移除记录，请从管理分组或队列恢复");
    List<JSONObject> rows =
        store.query(
            "SELECT * FROM copies WHERE asset=? AND group_name=? AND state='ready'", id, group);
    if (rows.isEmpty()) return;
    JSONObject row = rows.get(0);
    if (group.isEmpty() || row.getInt("managed") != 1 || row.getString("content_hash").isEmpty())
      throw new IOException("原相册来源或未核验副本不可在此移除；请保留原文件");
    store.enqueue(
        "remove",
        id,
        "",
        new JSONObject()
            .put("group", group)
            .put("target", row.getString("uri"))
            .put("hash", row.getString("content_hash")));
  }

  void run(JSONObject task, JSONObject payload) throws Exception {
    if (payload.optBoolean("finished")) return;
    store.requireNoRename();
    activeTask = task.getString("id");
    String id = task.getString("asset"), group = payload.getString("group");
    String expected = payload.getString("hash"), target = payload.getString("target");
    if (group.isEmpty() || !expected.matches("[a-f0-9]{64}"))
      throw new IOException("移除记录不完整，未删除文件");
    interrupted();
    if (!store
        .query(
            "SELECT id FROM tasks WHERE id!=? AND state!='done' AND (asset=? OR type='download')"
                + " LIMIT 1",
            task.getString("id"),
            id)
        .isEmpty()) throw new IOException("存在未完成的整理或传输；保留文件，先处理队列");
    JSONObject asset = store.asset(id);
    List<JSONObject> copies =
        store.query("SELECT * FROM copies WHERE asset=? AND group_name=?", id, group);
    if (copies.isEmpty()) {
      if (!payload.has("retained")) throw new IOException("归属已变化，未删除文件");
      verify(payload.getString("retained"), expected);
      payload.put("finished", true);
      return;
    }
    JSONObject copy = copies.get(0);
    if (copy.getInt("managed") != 1
        || !copy.getString("state").equals("ready")
        || !copy.getString("uri").equals(target)
        || !copy.getString("content_hash").equals(expected))
      throw new IOException("分组副本记录已变化，未删除文件");
    Uri uri = Uri.parse(target);
    String volume = uri.getPathSegments().get(0);
    String version = MediaStore.getVersion(context, volume);
    if (payload.has("version") && !version.equals(payload.getString("version")))
      throw new IOException("系统媒体库版本已变化，请保留记录和文件，未继续删除");
    JSONObject current = metadata(uri);
    if (current == null && !payload.has("retained")) throw new IOException("目标分组文件缺失或不可访问，未更改归属");
    if (current != null) owned(current, asset.getString("mime"), group);
    if (!payload.has("retained")) {
      verify(target, expected);
      // Every visible version must agree before any destructive step.
      verify(asset.getString("uri"), expected);
      String retained = "";
      boolean managedGroupRemains = false;
      for (JSONObject row :
          store.query("SELECT * FROM copies WHERE asset=? AND group_name!=?", id, group)) {
        if (!row.getString("state").equals("ready")) throw new IOException("还有未完成副本，请先恢复本地整理");
        verify(row.getString("uri"), expected);
        if (row.getInt("managed") == 1 && !row.getString("group_name").isEmpty())
          managedGroupRemains = true;
        if (retained.isEmpty()) retained = row.getString("uri");
      }
      if (!managedGroupRemains) {
        media.copyFile(id, "");
        retained =
            store
                .query(
                    "SELECT uri FROM copies WHERE asset=? AND group_name='' AND state='ready'", id)
                .get(0)
                .getString("uri");
      }
      verify(retained, expected);
      interrupted();
      store.getWritableDatabase().beginTransaction();
      try {
        interrupted();
        payload.put("retained", retained).put("version", version);
        store.task(task.getString("id"), "running", payload, "");
        store.getWritableDatabase().setTransactionSuccessful();
      } finally {
        store.getWritableDatabase().endTransaction();
      }
    }
    String retained = payload.getString("retained");
    if (retained.equals(target)) throw new IOException("保留位置与删除位置重复，已停止");
    verify(retained, expected);
    for (JSONObject remaining :
        store.query("SELECT uri,state FROM copies WHERE asset=? AND group_name!=?", id, group)) {
      if (!remaining.getString("state").equals("ready")) throw new IOException("保留副本尚未完成，未删除文件");
      verify(remaining.getString("uri"), expected);
    }
    if (current != null) {
      JSONObject before = metadata(uri);
      if (before == null) throw new IOException("核验时目标文件消失，请重试恢复");
      owned(before, asset.getString("mime"), group);
      verify(target, expected);
      JSONObject after = metadata(uri);
      if (after == null || !before.toString().equals(after.toString()))
        throw new IOException("目标副本在核验期间变化，未删除");
      interrupted();
      // MediaStore offers no atomic content-hash predicate. Generation guards known row changes;
      // other apps retaining an already-open write FD remain a documented platform boundary.
      int deleted;
      try {
        deleted =
            context
                .getContentResolver()
                .delete(
                    uri,
                    "generation_modified=? AND _size=? AND is_pending=0",
                    new String[] {before.getString("generation"), before.getString("size")});
      } catch (SecurityException denied) {
        throw new IOException("系统拒绝删除：权限或副本版本已变化；保留文件与恢复记录", denied);
      }
      if (deleted != 1 && metadata(uri) != null) throw new IOException("系统未删除副本或副本刚发生变化，保留任务待重试");
    }
    // A crash after delete is recoverable from retained+hash; never delete a second file here.
    verify(retained, expected);
    store.getWritableDatabase().beginTransaction();
    try {
      store
          .getWritableDatabase()
          .execSQL(
              "UPDATE assets SET uri=?,hash=?,available=1 WHERE id=?",
              new Object[] {retained, expected, id});
      store
          .getWritableDatabase()
          .execSQL(
              "DELETE FROM copies WHERE asset=? AND group_name=? AND uri=?",
              new Object[] {id, group, target});
      JSONObject completed = new JSONObject(payload.toString()).put("finished", true);
      store.task(task.getString("id"), "running", completed, "");
      store.getWritableDatabase().setTransactionSuccessful();
    } finally {
      store.getWritableDatabase().endTransaction();
    }
    payload.put("finished", true);
  }

  static void cancelUnprepared(Store store, String taskId) throws Exception {
    android.content.ContentValues values = new android.content.ContentValues();
    values.put("state", "done");
    values.put("error", "用户取消：尚未记录删除意图，文件与归属保留");
    int changed =
        store
            .getWritableDatabase()
            .update(
                "tasks",
                values,
                "id=? AND type='remove' AND state IN ('queued','failed','paused') AND"
                    + " json_extract(payload,'$.retained') IS NULL",
                new String[] {taskId});
    if (changed != 1) throw new IOException("已进入删除恢复步骤或任务正在运行，不能取消；请在队列恢复");
  }

  private void interrupted() throws Exception {
    if (Thread.currentThread().isInterrupted()
        || store.query("SELECT id FROM tasks WHERE id=? AND state='running'", activeTask).isEmpty())
      throw new InterruptedIOException("移除已暂停，已保留恢复记录");
  }

  private void verify(String value, String expected) throws Exception {
    try (InputStream input = new Media(context, store).logicalInput(Uri.parse(value))) {
      if (input == null || !Core.hash(input).sha256().equals(expected))
        throw new IOException("文件内容已变化，保留所有文件并停止移除；请先核对版本");
    }
  }

  private JSONObject metadata(Uri uri) throws Exception {
    if (!"content".equals(uri.getScheme()) || !MediaStore.AUTHORITY.equals(uri.getAuthority()))
      throw new IOException("只能移除已登记的系统媒体副本");
    try (Cursor c =
        context
            .getContentResolver()
            .query(
                uri,
                new String[] {
                  "owner_package_name",
                  "relative_path",
                  "is_pending",
                  "generation_modified",
                  "_size"
                },
                null,
                null,
                null)) {
      if (c == null) throw new IOException("系统媒体库无法查询，未删除文件");
      if (!c.moveToFirst()) return null;
      return new JSONObject()
          .put("owner", c.isNull(0) ? "" : c.getString(0))
          .put("path", c.getString(1))
          .put("pending", c.getInt(2))
          .put("generation", c.getLong(3))
          .put("size", c.getLong(4));
    }
  }

  private void owned(JSONObject row, String mime, String group) throws Exception {
    String root =
        mime.startsWith("image/") ? "Pictures" : mime.startsWith("video/") ? "Movies" : "Music";
    if (!context.getPackageName().equals(row.getString("owner"))
        || row.getInt("pending") != 0
        || !row.getString("path").equals(root + "/Pimg/" + group + "/"))
      throw new IOException("副本的所有者、位置或发布状态已变化；原相册和其他App文件不可移除");
  }
}
