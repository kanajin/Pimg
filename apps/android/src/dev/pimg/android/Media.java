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
import org.json.*;

final class Media {
  final Context context;
  final Store store;

  Media(Context context, Store store) {
    this.context = context;
    this.store = store;
  }

  boolean granted(String p) {
    return context.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
  }

  String access() {
    return "图片/视频："
        + (granted(Manifest.permission.READ_MEDIA_IMAGES)
                && granted(Manifest.permission.READ_MEDIA_VIDEO)
            ? "完整授权"
            : granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) ? "仅所选素材" : "未完整授权")
        + " · 音频："
        + (granted(Manifest.permission.READ_MEDIA_AUDIO) ? "已授权" : "未授权");
  }

  void scan() throws Exception {
    store.requireNoCrop();
    store.getWritableDatabase().execSQL("UPDATE assets SET available=0");
    for (String volume : MediaStore.getExternalVolumeNames(context)) {
      scanCollection(MediaStore.Images.Media.getContentUri(volume));
      scanCollection(MediaStore.Video.Media.getContentUri(volume));
      scanCollection(MediaStore.Audio.Media.getContentUri(volume));
    }
    // App-owned managed copies remain readable without broad library permission.
    try (Cursor rows =
        store
            .getReadableDatabase()
            .rawQuery("SELECT asset,uri FROM copies WHERE state='ready'", null)) {
      while (rows.moveToNext()) {
        try (android.content.res.AssetFileDescriptor readable =
            context
                .getContentResolver()
                .openAssetFileDescriptor(Uri.parse(rows.getString(1)), "r")) {
          if (readable != null)
            store
                .getWritableDatabase()
                .execSQL(
                    "UPDATE assets SET available=1 WHERE id=?", new Object[] {rows.getString(0)});
        } catch (IOException | SecurityException ignored) {
        }
      }
    }
  }

  void scanSelected(List<String> sources, List<String> types) throws Exception {
    store.requireNoCrop();
    java.util.Set<String> volumes = MediaStore.getExternalVolumeNames(context);
    for (String source : sources) {
      int split = source.indexOf('\n');
      if (split <= 0) throw new IOException("相册来源记录无效");
      String volume = source.substring(0, split), path = source.substring(split + 1);
      if (!volumes.contains(volume)) throw new IOException("所选相册所在存储卷不可用");
      for (String type : types) {
        Uri collection =
            type.equals("image/")
                ? MediaStore.Images.Media.getContentUri(volume)
                : type.equals("video/")
                    ? MediaStore.Video.Media.getContentUri(volume)
                    : MediaStore.Audio.Media.getContentUri(volume);
        scanCollection(
            collection, "is_pending=0 AND is_trashed=0 AND relative_path=?", new String[] {path});
      }
    }
  }

  private void scanCollection(Uri collection) throws Exception {
    scanCollection(collection, "is_pending=0 AND is_trashed=0", null);
  }

  private void scanCollection(Uri collection, String selection, String[] args) throws Exception {
    String[] columns = {
      "_id",
      "_display_name",
      "mime_type",
      "_size",
      "date_modified",
      "relative_path",
      "owner_package_name"
    };
    try (Cursor c =
        context
            .getContentResolver()
            .query(collection, columns, selection, args, "date_added DESC")) {
      if (c == null) return;
      while (c.moveToNext()) {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
        String uri = ContentUris.withAppendedId(collection, c.getLong(0)).toString();
        List<JSONObject> known = store.query("SELECT asset FROM copies WHERE uri=?", uri);
        if (!known.isEmpty()) {
          store
              .getWritableDatabase()
              .execSQL(
                  "UPDATE assets SET size=?,modified=? WHERE uri=?",
                  new Object[] {c.getLong(3), c.getLong(4), uri});
          store
              .getWritableDatabase()
              .execSQL(
                  "UPDATE assets SET available=1 WHERE id=?",
                  new Object[] {known.get(0).getString("asset")});
          continue;
        }
        ContentValues v = new ContentValues();
        v.put("name", c.getString(1));
        v.put("mime", c.getString(2) == null ? "application/octet-stream" : c.getString(2));
        v.put("size", c.getLong(3));
        v.put("modified", c.getLong(4));
        v.put("available", 1);
        List<JSONObject> prior =
            store.query("SELECT id,size,modified FROM assets WHERE uri=?", uri);
        if (prior.isEmpty()) {
          String id = UUID.randomUUID().toString();
          v.put("id", id);
          v.put("uri", uri);
          store.getWritableDatabase().insertOrThrow("assets", null, v);
          String path = c.getString(5);
          if (path != null && !path.isBlank() && !context.getPackageName().equals(c.getString(6))) {
            String album = albumGroup(collection.getPathSegments().get(0), path);
            store
                .getWritableDatabase()
                .execSQL(
                    "INSERT OR IGNORE INTO groups_table(name) VALUES (?)", new Object[] {album});
            store
                .getWritableDatabase()
                .execSQL(
                    "INSERT OR IGNORE INTO copies(asset,group_name,uri,state) VALUES"
                        + " (?,?,?,'ready')",
                    new Object[] {id, album, uri});
          }
        } else {
          if (prior.get(0).getLong("size") != c.getLong(3)
              || prior.get(0).getLong("modified") != c.getLong(4)) v.put("hash", "");
          store.getWritableDatabase().update("assets", v, "uri=?", new String[] {uri});
        }
      }
    } catch (SecurityException ignored) {
      /* Permission can be revoked while querying; UI shows current grant. */
    }
  }

  static final class ReadConflict extends IOException {
    ReadConflict(String message) {
      super(message);
    }
  }

  InputStream logicalInput(Uri uri) throws IOException {
    try {
      List<JSONObject> mapping =
          store.query("SELECT raw_hash FROM logical_reads WHERE uri=?", uri.toString());
      if (!mapping.isEmpty()) {
        try (InputStream raw =
            context.getContentResolver().openInputStream(MediaStore.setRequireOriginal(uri))) {
          if (raw == null || !Core.hash(raw).sha256().equals(mapping.get(0).getString("raw_hash")))
            throw new ReadConflict("还原原件已被外部修改；不再使用旧脱敏视图");
        }
        Uri redacted = MediaStore.getRedactedUri(context.getContentResolver(), uri);
        if (redacted == null) throw new IOException("系统无法提供已核验的脱敏读取，保留原件");
        uri = redacted;
      }
      return context.getContentResolver().openInputStream(uri);
    } catch (org.json.JSONException | java.security.NoSuchAlgorithmException e) {
      throw new IOException(e);
    }
  }

  InputStream open(JSONObject asset) throws Exception {
    store.requireActive(asset.getString("id"));
    try {
      InputStream s = logicalInput(Uri.parse(asset.getString("uri")));
      if (s != null) return s;
    } catch (ReadConflict conflict) {
      throw conflict;
    } catch (IOException | SecurityException ignored) {
    }
    for (JSONObject row :
        store.query(
            "SELECT uri FROM copies WHERE asset=? AND state='ready'", asset.getString("id"))) {
      try {
        InputStream s = logicalInput(Uri.parse(row.getString("uri")));
        if (s != null) return s;
      } catch (ReadConflict conflict) {
        throw conflict;
      } catch (IOException | SecurityException ignored) {
      }
    }
    throw new IOException("素材权限已撤销或文件不存在，请重新授权后重试");
  }

  Uri playable(JSONObject asset) throws Exception {
    store.requireActive(asset.getString("id"));
    try (android.content.res.AssetFileDescriptor fd =
        context
            .getContentResolver()
            .openAssetFileDescriptor(Uri.parse(asset.getString("uri")), "r")) {
      if (fd != null) return Uri.parse(asset.getString("uri"));
    } catch (IOException | SecurityException ignored) {
    }
    for (JSONObject copy :
        store.query(
            "SELECT uri FROM copies WHERE asset=? AND state='ready'", asset.getString("id"))) {
      Uri candidate = Uri.parse(copy.getString("uri"));
      try (android.content.res.AssetFileDescriptor fd =
          context.getContentResolver().openAssetFileDescriptor(candidate, "r")) {
        if (fd != null) return candidate;
      } catch (IOException | SecurityException unavailable) {
      }
    }
    throw new IOException("文件不可访问");
  }

  Uri create(String name, String mime, String group) throws IOException {
    Uri collection;
    String root;
    if (mime.startsWith("image/")) {
      collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
      root = "Pictures";
    } else if (mime.startsWith("video/")) {
      collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
      root = "Movies";
    } else if (mime.startsWith("audio/")) {
      collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
      root = "Music";
    } else throw new IOException("仅支持系统媒体库中的图片、视频与音频");
    ContentValues v = new ContentValues();
    v.put(MediaStore.MediaColumns.DISPLAY_NAME, Core.safeFilename(name));
    v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
    v.put(MediaStore.MediaColumns.RELATIVE_PATH, root + "/Pimg/" + group + "/");
    v.put(MediaStore.MediaColumns.IS_PENDING, 1);
    Uri uri = context.getContentResolver().insert(collection, v);
    if (uri == null) throw new IOException("系统未能创建媒体文件");
    return uri;
  }

  void publish(Uri uri) {
    ContentValues v = new ContentValues();
    v.put(MediaStore.MediaColumns.IS_PENDING, 0);
    context.getContentResolver().update(uri, v, null, null);
  }

  String albumGroup(String volume, String path) throws Exception {
    String key = volume + "\n" + path;
    List<JSONObject> existing = store.query("SELECT group_name FROM album_map WHERE source=?", key);
    if (!existing.isEmpty()) return existing.get(0).getString("group_name");
    String preferred = Core.album(path);
    String name = preferred;
    String digest =
        Core.hex(
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    for (int suffix = 8; ; suffix += 4) {
      boolean occupied = false;
      for (JSONObject row : store.query("SELECT name FROM groups_table"))
        if (Core.groupKey(row.getString("name")).equals(Core.groupKey(name))) {
          occupied = true;
          break;
        }
      if (!occupied) break;
      if (suffix > 64) throw new IOException("相册名称映射冲突，请保留现状并检查");
      String tail = " (" + digest.substring(0, suffix) + ")";
      String prefix = preferred;
      while ((prefix + tail).getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 180)
        prefix = prefix.substring(0, prefix.offsetByCodePoints(prefix.length(), -1));
      name = prefix + tail;
    }
    store.getWritableDatabase().beginTransaction();
    try {
      store
          .getWritableDatabase()
          .execSQL("INSERT INTO groups_table(name) VALUES (?)", new Object[] {name});
      store
          .getWritableDatabase()
          .execSQL("INSERT INTO album_map VALUES (?,?)", new Object[] {key, name});
      store.getWritableDatabase().setTransactionSuccessful();
    } finally {
      store.getWritableDatabase().endTransaction();
    }
    return name;
  }

  String canonicalGroup(String input) throws Exception {
    String name = Core.groupName(input);
    for (JSONObject group : store.query("SELECT name FROM groups_table"))
      if (Core.groupKey(group.getString("name")).equals(Core.groupKey(name)))
        return group.getString("name");
    return name;
  }

  void copy(String id, String group) throws Exception {
    store.requireNoRemoval(id);
    copyFile(id, canonicalGroup(group));
  }

  void copyFile(String id, String group) throws Exception {
    JSONObject asset = store.asset(id);
    if (!group.isEmpty())
      store
          .getWritableDatabase()
          .execSQL("INSERT OR IGNORE INTO groups_table(name) VALUES (?)", new Object[] {group});
    List<JSONObject> copies =
        store.query("SELECT * FROM copies WHERE asset=? AND group_name=?", id, group);
    Uri uri = null;
    if (!copies.isEmpty()) {
      JSONObject existing = copies.get(0);
      uri = Uri.parse(existing.getString("uri"));
      if (existing.getString("state").equals("pending")) {
        boolean present = false, published = false;
        try (Cursor state =
            context
                .getContentResolver()
                .query(uri, new String[] {MediaStore.MediaColumns.IS_PENDING}, null, null, null)) {
          if (state != null && state.moveToFirst()) {
            present = true;
            published = state.getInt(0) == 0;
          }
        }
        if (!present) uri = null;
        else if (published) {
          Core.Hashes source, actual;
          try (InputStream in = open(asset)) {
            source = Core.hash(in);
          }
          try (InputStream in = logicalInput(uri)) {
            if (in == null) throw new IOException("已发布副本不可读");
            actual = Core.hash(in);
          }
          String expected = existing.optString("content_hash", "");
          if (!actual.sha256().equals(source.sha256())
              || (!expected.isEmpty() && !actual.sha256().equals(expected)))
            throw new IOException("中断后已发布的副本被修改，保留文件并停止恢复");
          store
              .getWritableDatabase()
              .execSQL(
                  "UPDATE copies SET state='ready',content_hash=? WHERE asset=? AND group_name=?",
                  new Object[] {actual.sha256(), id, group});
          return;
        }
      }
      if (existing.getString("state").equals("ready")) {
        Core.Hashes source;
        try (InputStream in = open(asset)) {
          source = Core.hash(in);
        }
        Core.Hashes copy = null;
        try (InputStream in = logicalInput(uri)) {
          if (in != null) copy = Core.hash(in);
        } catch (FileNotFoundException missing) {
        }
        if (copy != null) {
          String expected = existing.optString("content_hash", "");
          if (!copy.sha256().equals(source.sha256())
              || (!expected.isEmpty() && !copy.sha256().equals(expected)))
            throw new IOException("分组副本或相册原件已被外部修改；保留文件，需人工确认版本");
          return;
        }
        uri = null;
      }
    }
    if (uri == null)
      uri =
          create(asset.getString("name"), asset.getString("mime"), group.isEmpty() ? "未分组" : group);
    store
        .getWritableDatabase()
        .execSQL(
            "INSERT OR REPLACE INTO copies(asset,group_name,uri,state,managed) VALUES"
                + " (?,?,?,'pending',1)",
            new Object[] {id, group, uri.toString()});
    checkSpace(asset.getLong("size"));
    Core.Hashes source;
    try (InputStream in = open(asset);
        OutputStream out = context.getContentResolver().openOutputStream(uri, "wt")) {
      if (out == null) throw new IOException("无法写入本地分组");
      byte[] bytes = new byte[65536];
      int n;
      while ((n = in.read(bytes)) != -1) {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
        out.write(bytes, 0, n);
      }
    }
    try (InputStream in = open(asset)) {
      source = Core.hash(in);
    }
    try (InputStream in = logicalInput(uri)) {
      if (in == null || !Core.hash(in).sha256().equals(source.sha256()))
        throw new IOException("本地副本校验失败，保留待恢复记录");
    }
    // Publication can be repeated after process death; the pending DB row retains ownership.
    publish(uri);
    store
        .getWritableDatabase()
        .execSQL(
            "UPDATE copies SET state='ready',content_hash=? WHERE asset=? AND group_name=?",
            new Object[] {source.sha256(), id, group});
    store
        .getWritableDatabase()
        .execSQL(
            "UPDATE assets SET hash=?,size=? WHERE id=?",
            new Object[] {source.sha256(), source.size(), id});
  }

  void checkSpace(long bytes) throws IOException {
    long free =
        new StatFs(Environment.getExternalStorageDirectory().getAbsolutePath()).getAvailableBytes();
    if (free < bytes + 128L * 1024 * 1024) throw new IOException("本机空间不足，至少保留128 MiB余量");
  }
}
