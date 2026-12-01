package dev.pimg.android;

import android.Manifest;
import android.content.*;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import java.io.*;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import org.json.*;

/** System trash flags plus non-expiring private raw-byte backups, never DB-only hiding. */
final class LocalTrash {
  static final ReentrantLock LOCK = new ReentrantLock();
  final Context context;
  final Store store;
  final ImageCrop files;

  LocalTrash(Context c, Store s) {
    context = c;
    store = s;
    files = new ImageCrop(c, s);
  }

  File directory(String key) throws IOException {
    if (!key.matches("[a-f0-9-]{36}")) throw new IOException("回收记录无效");
    File f = new File(context.getFilesDir(), "trash-backups/" + key);
    if (!f.isDirectory() && !f.mkdirs()) throw new IOException("无法建立回收备份目录");
    return f;
  }

  JSONObject meta(String value) throws Exception {
    Uri u = Uri.parse(value);
    if (!"content".equals(u.getScheme()) || !MediaStore.AUTHORITY.equals(u.getAuthority()))
      throw new IOException("只处理已登记的系统媒体");
    Bundle args = new Bundle();
    args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
    args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
    try (Cursor c =
        context
            .getContentResolver()
            .query(
                u,
                new String[] {
                  "_display_name",
                  "mime_type",
                  "relative_path",
                  "owner_package_name",
                  "is_pending",
                  "is_trashed",
                  "_size",
                  "date_expires"
                },
                args,
                null)) {
      if (c == null) throw new IOException("系统媒体查询失败");
      if (!c.moveToFirst()) return null;
      return new JSONObject()
          .put("uri", value)
          .put("name", c.getString(0))
          .put("mime", c.getString(1))
          .put("path", c.getString(2))
          .put("owner", c.getString(3) == null ? "" : c.getString(3))
          .put("pending", c.getInt(4))
          .put("trashed", c.getInt(5))
          .put("size", c.getLong(6))
          .put("expires", c.getLong(7))
          .put("volume", u.getPathSegments().get(0));
    }
  }

  void sameLocation(JSONObject expected, JSONObject actual) throws Exception {
    if (actual == null) throw new IOException("媒体URI缺失或不可访问，保留回收备份");
    for (String k : List.of("name", "mime", "path", "owner", "volume"))
      if (!actual.getString(k).equals(expected.getString(k)))
        throw new IOException("媒体位置或所有权改变，拒绝处理未知内容");
    if (actual.getInt("pending") != 0) throw new IOException("媒体尚未发布，保留记录");
  }

  JSONObject entry(String id) throws Exception {
    List<JSONObject> row = store.query("SELECT payload FROM trash_entries WHERE asset=?", id);
    if (row.isEmpty()) throw new IOException("缺少回收记录");
    return new JSONObject(row.get(0).getString("payload"));
  }

  void saveEntry(String id, JSONObject p, String state) {
    android.database.sqlite.SQLiteDatabase db = store.getWritableDatabase();
    db.beginTransaction();
    try {
      ContentValues v = new ContentValues();
      v.put("asset", id);
      v.put("payload", p.toString());
      v.put("state", state);
      if (store
              .getWritableDatabase()
              .insertWithOnConflict(
                  "trash_entries", null, v, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
          < 0) throw new android.database.sqlite.SQLiteException("回收记录提交失败");
      v.put("key", p.optString("key"));
      if (store
              .getWritableDatabase()
              .insertWithOnConflict(
                  "trash_history", null, v, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
          < 0) throw new android.database.sqlite.SQLiteException("备份历史提交失败");
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  void saveTask(String id, JSONObject p, String state, String error) {
    files.save(id, p, state, error);
  }

  JSONObject task(String id) throws Exception {
    return store.query("SELECT * FROM tasks WHERE id=? AND type='trash'", id).get(0);
  }

  boolean needsLocation(Collection<String> ids) throws Exception {
    for (String id : ids) {
      List<JSONObject> rows = store.query("SELECT uri FROM copies WHERE asset=?", id);
      rows.add(new JSONObject().put("uri", store.asset(id).getString("uri")));
      for (JSONObject row : rows) {
        JSONObject m = meta(row.getString("uri"));
        if (m != null
            && !context.getPackageName().equals(m.getString("owner"))
            && !m.getString("mime").startsWith("audio/")) return true;
      }
    }
    return false;
  }

  String prepare(Collection<String> selected, boolean restore) throws Exception {
    LOCK.lock();
    String tid = UUID.randomUUID().toString();
    JSONObject p =
        new JSONObject()
            .put("ids", new JSONArray(new LinkedHashSet<>(selected)))
            .put("restore", restore)
            .put("phase", "preparing");
    boolean inserted = false;
    try {
      JSONArray ids = p.getJSONArray("ids");
      if (ids.length() == 0 || ids.length() > 72) throw new IOException("每批选择1至72份素材");
      store.getWritableDatabase().beginTransaction();
      try {
        if (!store.query("SELECT id FROM tasks WHERE state!='done' LIMIT 1").isEmpty())
          throw new IOException("先完成或安全取消其他整理/传输与恢复任务，再处理回收站");
        for (int i = 0; i < ids.length(); i++)
          if (store.asset(ids.getString(i)).getInt("trashed") != (restore ? 1 : 0))
            throw new IOException("素材回收状态已变化，请刷新");
        ContentValues v = new ContentValues();
        v.put("id", tid);
        v.put("type", "trash");
        v.put("asset", ids.getString(0));
        v.put("origin", "");
        v.put("payload", p.toString());
        v.put("state", "paused");
        v.put("updated", System.currentTimeMillis());
        store.getWritableDatabase().insertOrThrow("tasks", null, v);
        inserted = true;
        store.getWritableDatabase().setTransactionSuccessful();
      } finally {
        store.getWritableDatabase().endTransaction();
      }
      int count = 0;
      for (int i = 0; i < ids.length(); i++) {
        String id = ids.getString(i);
        if (restore) {
          JSONObject old = entry(id);
          count += old.getJSONArray("targets").length();
          verifyBackups(old);
          continue;
        }
        JSONObject asset = store.asset(id);
        String key = UUID.randomUUID().toString();
        File dir = directory(key);
        JSONArray targets = new JSONArray();
        Set<String> uris = new LinkedHashSet<>();
        uris.add(asset.getString("uri"));
        List<JSONObject> copies = store.query("SELECT * FROM copies WHERE asset=?", id);
        for (JSONObject cp : copies) {
          if (!cp.getString("state").equals("ready")) throw new IOException("存在未完成副本，未移入回收站");
          uris.add(cp.getString("uri"));
        }
        JSONObject record =
            new JSONObject()
                .put("key", key)
                .put("asset", asset)
                .put("copies", new JSONArray(copies))
                .put("targets", targets)
                .put("created", System.currentTimeMillis())
                .put("batch", tid);
        saveEntry(id, record, "preparing");
        long need = 0;
        for (String uri : uris) {
          JSONObject m = meta(uri);
          if (m == null || m.getInt("pending") != 0 || m.getInt("trashed") != 0)
            throw new IOException("原件已变化、缺失或已在系统回收站，未隐藏素材");
          need = Math.addExact(need, m.getLong("size"));
        }
        if (new StatFs(dir.getPath()).getAvailableBytes() < need + 128L * 1024 * 1024)
          throw new IOException("私有回收备份空间不足；保留至少128MiB，原件不变");
        for (String uri : uris) {
          JSONObject m = meta(uri);
          boolean usedRedacted = false;
          String visible = files.readableHash(m, false);
          if (!asset.optString("hash").isEmpty() && !visible.equals(asset.getString("hash"))) {
            Uri redacted = MediaStore.getRedactedUri(context.getContentResolver(), Uri.parse(uri));
            if (redacted == null) throw new IOException("当前原件/副本与素材版本不同，保留外部内容并停止回收");
            try (InputStream in = context.getContentResolver().openInputStream(redacted)) {
              if (in == null || !Core.hash(in).sha256().equals(asset.getString("hash")))
                throw new IOException("当前原件/副本与素材版本不同，保留外部内容并停止回收");
            }
            visible = asset.getString("hash");
            usedRedacted = true;
          }
          for (JSONObject cp : copies)
            if (cp.getString("uri").equals(uri)
                && !cp.optString("content_hash").isEmpty()
                && !visible.equals(cp.getString("content_hash")))
              throw new IOException("副本内容发生外部改写，未回收");
          String filename = Integer.toString(targets.length());
          m.put("backup", filename).put("visible_hash", visible).put("hash", "");
          targets.put(m);
          saveEntry(id, record, "preparing");
          File f = new File(dir, filename);
          if (new StatFs(dir.getPath()).getAvailableBytes()
              < m.getLong("size") + 128L * 1024 * 1024) throw new IOException("备份过程中空间不足，原件不变");
          try (InputStream in = files.input(m);
              FileOutputStream out = new FileOutputStream(f)) {
            ImageCrop.transfer(in, out);
            out.getFD().sync();
          }
          String h = files.fileHash(f);
          if (!h.equals(files.hash(m))) throw new IOException("原件备份时发生变化，未请求系统回收");
          sameLocation(m, meta(uri));
          m.put("hash", h);
          if (usedRedacted)
            store
                .getWritableDatabase()
                .execSQL(
                    "INSERT OR REPLACE INTO logical_reads VALUES (?,?)", new Object[] {uri, h});
          saveEntry(id, record, "preparing");
          count++;
        }
        saveEntry(id, record, "prepared");
      }
      if (count > 1000) throw new IOException("此批超过1000个真实文件，请取消并分批");
      p.put("phase", "prepared").put("files", count);
      saveTask(tid, p, "paused", "");
      return tid;
    } catch (Exception e) {
      if (inserted) saveTask(tid, p, "paused", TransferEngine.friendly(e));
      throw e;
    } finally {
      LOCK.unlock();
    }
  }

  void verifyBackups(JSONObject p) throws Exception {
    File dir = directory(p.getString("key"));
    JSONArray targets = p.getJSONArray("targets");
    for (int i = 0; i < targets.length(); i++) {
      JSONObject m = targets.getJSONObject(i);
      if (!files.fileHash(new File(dir, m.getString("backup"))).equals(m.getString("hash")))
        throw new IOException("回收私有备份损坏或缺失；未更改其他文件");
    }
  }

  boolean fullRead(String mime) {
    String permission =
        mime.startsWith("image/")
            ? Manifest.permission.READ_MEDIA_IMAGES
            : mime.startsWith("video/")
                ? Manifest.permission.READ_MEDIA_VIDEO
                : Manifest.permission.READ_MEDIA_AUDIO;
    return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
  }

  List<Uri> requestUris(String tid) throws Exception {
    LOCK.lock();
    try {
      JSONObject task = task(tid), p = new JSONObject(task.getString("payload"));
      if (task.getString("error").startsWith("用户取消")) throw new IOException("回收操作已取消，旧回调不能重启");
      if (task.getString("state").equals("done")) return List.of();
      if (!p.getString("phase").equals("prepared") && !p.getString("phase").equals("requested"))
        throw new IOException("备份准备未完成，先取消再重新选择");
      boolean restore = p.getBoolean("restore");
      List<Uri> uris = new ArrayList<>();
      JSONArray ids = p.getJSONArray("ids");
      for (int i = 0; i < ids.length(); i++) {
        JSONObject record = entry(ids.getString(i));
        verifyBackups(record);
        JSONArray rows = record.getJSONArray("targets");
        for (int j = 0; j < rows.length(); j++) {
          JSONObject old = rows.getJSONObject(j),
              actual = meta(old.optString("restored_uri", old.getString("uri")));
          if (actual == null) {
            if (!restore) throw new IOException("原文件缺失，不能伪报回收成功");
            if (!fullRead(old.getString("mime"))
                || !MediaStore.getExternalVolumeNames(context).contains(old.getString("volume")))
              throw new IOException("无法区分权限/卷丢失与已过期；请完整授权并接回原存储卷再还原");
            continue;
          }
          if (old.has("restored_uri")) {
            if (!context.getPackageName().equals(actual.getString("owner"))
                || !actual.getString("name").equals(old.getString("name"))
                || !actual.getString("path").equals(old.getString("path")))
              throw new IOException("重建文件位置/所有权变化");
            if (actual.getInt("pending") == 0 && !files.hash(actual).equals(old.getString("hash")))
              throw new IOException("重建文件已变化，未覆盖");
            continue;
          }
          sameLocation(old, actual);
          if (!files.hash(actual).equals(old.getString("hash")))
            throw new IOException("原文件内容已被修改，保留备份并停止回收/还原");
          if (actual.getInt("trashed") != (restore ? 0 : 1))
            uris.add(Uri.parse(old.getString("uri")));
        }
      }
      p.put("phase", "requested");
      saveTask(tid, p, "paused", "");
      return uris;
    } finally {
      LOCK.unlock();
    }
  }

  void complete(String tid) throws Exception {
    LOCK.lock();
    try {
      JSONObject task = task(tid), p = new JSONObject(task.getString("payload"));
      if (task.getString("error").startsWith("用户取消")) throw new IOException("已取消的回收操作不能重启");
      if (task.getString("state").equals("done")) return;
      if (!p.getString("phase").equals("requested")) throw new IOException("尚未核对系统请求，未提交");
      boolean restore = p.getBoolean("restore");
      JSONArray ids = p.getJSONArray("ids");
      for (int i = 0; i < ids.length(); i++) {
        String id = ids.getString(i);
        JSONObject record = entry(id);
        verifyBackups(record);
        JSONArray rows = record.getJSONArray("targets");
        for (int j = 0; j < rows.length(); j++) {
          JSONObject old = rows.getJSONObject(j);
          String current = old.optString("restored_uri", old.getString("uri"));
          JSONObject actual = meta(current);
          if (restore
              && (actual == null || (old.has("restored_uri") && actual.getInt("pending") == 1))) {
            if (!fullRead(old.getString("mime"))
                || !MediaStore.getExternalVolumeNames(context).contains(old.getString("volume")))
              throw new IOException("权限或存储卷不可用，未从备份重建");
            recreate(id, record, old);
            actual = meta(old.getString("restored_uri"));
          }
          if (actual == null) throw new IOException("系统尚未完成所有文件，备份和记录保留");
          if (old.has("restored_uri")) {
            if (!context.getPackageName().equals(actual.getString("owner")))
              throw new IOException("重建文件所有权变化");
          } else sameLocation(old, actual);
          if (actual.getInt("trashed") != (restore ? 0 : 1)
              || !files.hash(actual).equals(old.getString("hash")))
            throw new IOException("系统拒绝或只完成部分文件；未提交素材状态，请重试或撤回");
          if (restore) {
            String expected = old.getString("visible_hash");
            String ordinary;
            try (InputStream in =
                context.getContentResolver().openInputStream(Uri.parse(actual.getString("uri")))) {
              if (in == null) throw new IOException("还原文件不可读");
              ordinary = Core.hash(in).sha256();
            }
            boolean redacted = false;
            if (!ordinary.equals(expected)) {
              Uri redactedUri =
                  MediaStore.getRedactedUri(
                      context.getContentResolver(), Uri.parse(actual.getString("uri")));
              if (redactedUri == null) throw new IOException("原始字节已保留，但系统脱敏视图不可用，未完成逻辑版本还原");
              try (InputStream in = context.getContentResolver().openInputStream(redactedUri)) {
                if (in == null || !Core.hash(in).sha256().equals(expected))
                  throw new IOException("还原后的脱敏字节不匹配原逻辑版本；保留备份与冲突，不修改原字节");
              }
              redacted = true;
            }
            old.put("logical_redacted", redacted);
            saveEntry(id, record, "restoring");
          }
        }
      }
      store.getWritableDatabase().beginTransaction();
      try {
        for (int i = 0; i < ids.length(); i++) {
          String id = ids.getString(i);
          JSONObject record = entry(id);
          if (restore) {
            JSONArray rows = record.getJSONArray("targets");
            String representative = store.asset(id).getString("uri");
            for (int j = 0; j < rows.length(); j++) {
              JSONObject old = rows.getJSONObject(j);
              String physical = old.optString("restored_uri", old.getString("uri"));
              store
                  .getWritableDatabase()
                  .delete("logical_reads", "uri=?", new String[] {old.getString("uri")});
              if (old.optBoolean("logical_redacted"))
                store
                    .getWritableDatabase()
                    .execSQL(
                        "INSERT OR REPLACE INTO logical_reads(uri,raw_hash) VALUES (?,?)",
                        new Object[] {physical, old.getString("hash")});
              if (old.has("restored_uri")) {
                String replacement = old.getString("restored_uri");
                store
                    .getWritableDatabase()
                    .execSQL(
                        "UPDATE copies SET uri=? WHERE asset=? AND uri=?",
                        new Object[] {replacement, id, old.getString("uri")});
                if (representative.equals(old.getString("uri"))) representative = replacement;
              }
            }
            store
                .getWritableDatabase()
                .execSQL(
                    "UPDATE assets SET uri=?,trashed=0,available=1 WHERE id=?",
                    new Object[] {representative, id});
          } else
            store
                .getWritableDatabase()
                .execSQL("UPDATE assets SET trashed=1,available=0 WHERE id=?", new Object[] {id});
          saveEntry(id, record, restore ? "restored" : "trashed");
        }
        saveTask(
            tid,
            new JSONObject(p.toString()).put("phase", restore ? "restored" : "trashed"),
            "done",
            "");
        store.getWritableDatabase().setTransactionSuccessful();
      } finally {
        store.getWritableDatabase().endTransaction();
      }
    } catch (Exception e) {
      JSONObject current = task(tid);
      if (!current.getString("state").equals("done"))
        saveTask(
            tid,
            new JSONObject(current.getString("payload")),
            "paused",
            TransferEngine.friendly(e));
      throw e;
    } finally {
      LOCK.unlock();
    }
  }

  private void recreate(String id, JSONObject record, JSONObject old) throws Exception {
    Uri collection =
        old.getString("mime").startsWith("image/")
            ? MediaStore.Images.Media.getContentUri(old.getString("volume"))
            : old.getString("mime").startsWith("video/")
                ? MediaStore.Video.Media.getContentUri(old.getString("volume"))
                : MediaStore.Audio.Media.getContentUri(old.getString("volume"));
    String path = old.getString("path"), name = old.getString("name");
    if (path.startsWith("/")
        || path.contains("..")
        || !path.endsWith("/")
        || !Core.safeFilename(name).equals(name)) throw new IOException("原路径不安全，保留备份");
    Bundle args = new Bundle();
    args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
    args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
    args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "relative_path=? AND _display_name=?");
    args.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[] {path, name});
    if (!old.has("restored_uri")) {
      try (Cursor c =
          context.getContentResolver().query(collection, new String[] {"_id"}, args, null)) {
        if (c == null || c.moveToFirst()) throw new IOException("原目录已有同名媒体或无法核对；未覆盖任何文件");
      }
      File backup = new File(directory(record.getString("key")), old.getString("backup"));
      new Media(context, store).checkSpace(backup.length());
      ContentValues v = new ContentValues();
      v.put("_display_name", name);
      v.put("relative_path", path);
      v.put("mime_type", old.getString("mime"));
      v.put("is_pending", 1);
      Uri created = context.getContentResolver().insert(collection, v);
      if (created == null) throw new IOException("系统拒绝在原相册位置创建文件");
      old.put("restored_uri", created.toString());
      saveEntry(id, record, "restoring");
    }
    Uri created = Uri.parse(old.getString("restored_uri"));
    JSONObject actual = meta(created.toString());
    if (actual == null
        || !context.getPackageName().equals(actual.getString("owner"))
        || !actual.getString("path").equals(path)
        || !actual.getString("name").equals(name)) throw new IOException("原位置冲突或系统改名，保留现场且不覆盖未知文件");
    if (actual.getInt("pending") == 1) {
      try (InputStream in =
              new FileInputStream(
                  new File(directory(record.getString("key")), old.getString("backup")));
          ParcelFileDescriptor fd =
              context.getContentResolver().openFileDescriptor(created, "rwt")) {
        if (fd == null) throw new IOException("无法写入重建文件");
        try (FileOutputStream out = new FileOutputStream(fd.getFileDescriptor())) {
          ImageCrop.transfer(in, out);
          out.flush();
          out.getFD().sync();
        }
      }
    }
    if (!files.hash(actual).equals(old.getString("hash")))
      throw new IOException("重建文件被修改或校验失败，不覆盖");
    new Media(context, store).publish(created);
  }

  void withdraw(String tid) throws Exception {
    if (!LOCK.tryLock()) throw new IOException("正在处理回收记录，稍后重试");
    try {
      JSONObject task = task(tid), p = new JSONObject(task.getString("payload"));
      if (task.getString("state").equals("done")) throw new IOException("操作已完成，请从回收站还原");
      if (p.getString("phase").equals("preparing")) {
        saveTask(tid, p, "done", "用户取消：备份准备阶段，未发系统请求");
        return;
      }
      boolean restore = p.getBoolean("restore");
      JSONArray ids = p.getJSONArray("ids");
      for (int i = 0; i < ids.length(); i++) {
        JSONObject record = entry(ids.getString(i));
        JSONArray rows = record.getJSONArray("targets");
        for (int j = 0; j < rows.length(); j++) {
          JSONObject old = rows.getJSONObject(j), actual = meta(old.getString("uri"));
          if (old.has("restored_uri")
              || actual == null
              || actual.getInt("trashed") != (restore ? 1 : 0))
            throw new IOException("系统已经部分执行，不能丢弃；请继续本次操作或先在系统还原已改项");
          sameLocation(old, actual);
          if (!files.hash(actual).equals(old.getString("hash")))
            throw new IOException("原件已有变化，保留恢复记录");
        }
      }
      saveTask(tid, p, "done", "用户取消：系统状态未改变，文件和备份保留");
    } finally {
      LOCK.unlock();
    }
  }
}
