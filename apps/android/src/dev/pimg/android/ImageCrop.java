package dev.pimg.android;

import android.content.*;
import android.database.Cursor;
import android.graphics.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import java.io.*;
import java.util.*;
import org.json.*;

/** Local crop journal. Files and SQLite are deliberately not claimed to be atomic. */
class ImageCrop {
  static final java.util.concurrent.locks.ReentrantLock LOCK =
      new java.util.concurrent.locks.ReentrantLock();
  final Context context;
  final Store store;
  final Media media;

  ImageCrop(Context context, Store store) {
    this.context = context;
    this.store = store;
    media = new Media(context, store);
  }

  File directory(String id) throws IOException {
    if (!id.matches("[a-f0-9-]{36}")) throw new IOException("裁剪记录无效");
    File f = new File(context.getFilesDir(), "crop-versions/" + id);
    if (!f.isDirectory() && !f.mkdirs()) throw new IOException("无法创建裁剪备份目录");
    return f;
  }

  JSONObject metadata(String value) throws Exception {
    Uri u = Uri.parse(value);
    if (!"content".equals(u.getScheme()) || !MediaStore.AUTHORITY.equals(u.getAuthority()))
      throw new IOException("只支持已登记的系统媒体");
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
                  "is_trashed"
                },
                null,
                null,
                null)) {
      if (c == null || !c.moveToFirst() || c.getInt(4) != 0 || c.getInt(5) != 0)
        throw new IOException("文件缺失、未发布或不可访问，保留原件");
      return new JSONObject()
          .put("uri", value)
          .put("name", c.getString(0))
          .put("mime", c.getString(1))
          .put("path", c.getString(2))
          .put("owner", c.getString(3) == null ? "" : c.getString(3))
          .put("volume_version", MediaStore.getVersion(context, u.getPathSegments().get(0)));
    }
  }

  Uri original(JSONObject meta) {
    Uri uri = Uri.parse(meta.optString("uri"));
    return (context.getPackageName().equals(meta.optString("owner"))
            || meta.optString("mime").startsWith("audio/"))
        ? uri
        : MediaStore.setRequireOriginal(uri);
  }

  InputStream input(JSONObject meta) throws IOException {
    InputStream in = context.getContentResolver().openInputStream(original(meta));
    if (in == null) throw new IOException("无法读取完整原件");
    return in;
  }

  InputStream readable(JSONObject meta, boolean raw) throws IOException {
    if (raw) return input(meta);
    InputStream in = new Media(context, store).logicalInput(Uri.parse(meta.optString("uri")));
    if (in == null) throw new IOException("无法读取素材");
    return in;
  }

  String readableHash(JSONObject meta, boolean raw) throws Exception {
    try (InputStream in = readable(meta, raw)) {
      return Core.hash(in).sha256();
    }
  }

  String hash(JSONObject meta) throws Exception {
    try (InputStream in = input(meta)) {
      return Core.hash(in).sha256();
    }
  }

  String fileHash(File file) throws Exception {
    try (InputStream in = new FileInputStream(file)) {
      return Core.hash(in).sha256();
    }
  }

  static void transfer(InputStream in, OutputStream out) throws IOException {
    byte[] b = new byte[65536];
    int n;
    while ((n = in.read(b)) != -1) {
      if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("裁剪已停止，备份与记录保留");
      out.write(b, 0, n);
    }
  }

  static Bitmap decode(ImageDecoder.Source source, Rect rect, boolean preview) throws IOException {
    return ImageDecoder.decodeBitmap(
        source,
        (decoder, info, src) -> {
          int w = info.getSize().getWidth(), h = info.getSize().getHeight();
          if (info.isAnimated()) throw new IllegalArgumentException("动态图不支持裁剪；不会静默只保存首帧");
          decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
          decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB));
          if (preview) {
            double scale = Math.min(1, 1536.0 / Math.max(w, h));
            decoder.setTargetSize(Math.max(1, (int) (w * scale)), Math.max(1, (int) (h * scale)));
          } else {
            if ((long) w * h > 16_000_000L)
              throw new IllegalArgumentException("原图超过1600万像素裁剪预算，未缩小原图；请用系统编辑器");
            if (rect == null
                || rect.left < 0
                || rect.top < 0
                || rect.right > w
                || rect.bottom > h
                || rect.width() < 1
                || rect.height() < 1
                || (long) rect.width() * rect.height() > 16_000_000L)
              throw new IllegalArgumentException("裁剪范围无效或超过1600万输出像素；不会缩成预览尺寸");
            Runtime runtime = Runtime.getRuntime();
            long used = runtime.totalMemory() - runtime.freeMemory();
            if (runtime.maxMemory() - used
                < ((long) w * h + (long) rect.width() * rect.height()) * 4 + 32L * 1024 * 1024)
              throw new IllegalArgumentException("当前可用解码堆不足，未降低输出尺寸；请关闭其他预览后重试");
            decoder.setCrop(rect);
          }
        });
  }

  JSONObject prepare(String assetId, Rect rect, boolean overwrite) throws Exception {
    LOCK.lock();
    try {
      store.getWritableDatabase().beginTransaction();
      String tid = UUID.randomUUID().toString();
      try {
        if (!store.query("SELECT id FROM tasks WHERE state!='done' LIMIT 1").isEmpty())
          throw new IOException("先完成或安全取消全部整理/传输，再裁剪；避免版本混合");
        store.requireActive(assetId);
        JSONObject asset = store.asset(assetId);
        if (!asset.getString("mime").startsWith("image/")) throw new IOException("仅图片支持裁剪");
        JSONObject p =
            new JSONObject()
                .put("asset_snapshot", asset)
                .put("groups", new JSONArray(store.groups(assetId)))
                .put("overwrite", overwrite)
                .put(
                    "rect", new JSONArray(new int[] {rect.left, rect.top, rect.right, rect.bottom}))
                .put("targets", new JSONArray())
                .put("phase", "preparing");
        ContentValues v = new ContentValues();
        v.put("id", tid);
        v.put("type", "crop");
        v.put("asset", assetId);
        v.put("origin", "");
        v.put("payload", p.toString());
        v.put("state", "paused");
        v.put("updated", System.currentTimeMillis());
        store.getWritableDatabase().insertOrThrow("tasks", null, v);
        store.getWritableDatabase().setTransactionSuccessful();
      } finally {
        store.getWritableDatabase().endTransaction();
      }
      JSONObject task = store.query("SELECT * FROM tasks WHERE id=?", tid).get(0);
      JSONObject p = new JSONObject(task.getString("payload"));
      try {
        JSONObject asset = p.getJSONObject("asset_snapshot"),
            first = metadata(asset.getString("uri"));
        String mime = overwrite ? first.getString("mime") : "image/png";
        if (overwrite && !mime.equals("image/png") && !mime.equals("image/jpeg"))
          throw new IOException("覆盖仅支持PNG/JPEG，保持扩展名与MIME；其他静态图片可另存PNG");
        if (overwrite
            && !(first
                .getString("name")
                .toLowerCase(Locale.ROOT)
                .matches(mime.equals("image/png") ? ".*\\.png" : ".*\\.jpe?g")))
          throw new IOException("原扩展名与编码不一致，拒绝覆盖");
        File dir = directory(tid), old = new File(dir, "original");
        media.checkSpace(asset.getLong("size") * 2 + 64L * 1024 * 1024);
        if (new StatFs(dir.getPath()).getAvailableBytes()
            < asset.getLong("size") + 192L * 1024 * 1024)
          throw new IOException("内部备份空间不足，至少保留128MiB余量");
        try (InputStream in = readable(first, overwrite);
            FileOutputStream out = new FileOutputStream(old)) {
          transfer(in, out);
          out.getFD().sync();
        }
        String rawHash = fileHash(old);
        String oldHash = readableHash(first, false);
        if (!rawHash.equals(readableHash(first, overwrite)))
          throw new IOException("原件读取中发生变化，未保存裁剪");
        first.put("old_hash", rawHash).put("backup", "original");
        LinkedHashMap<String, JSONObject> targets = new LinkedHashMap<>();
        targets.put(first.getString("uri"), first);
        for (JSONObject row : store.query("SELECT * FROM copies WHERE asset=?", assetId)) {
          if (!row.getString("state").equals("ready")) throw new IOException("副本未完成，未编辑");
          JSONObject meta = metadata(row.getString("uri"));
          if (!readableHash(meta, false).equals(oldHash))
            throw new IOException("副本或原件被外部改写，保留所有版本");
          if (overwrite && !meta.getString("mime").equals(mime))
            throw new IOException("副本MIME不一致，未覆盖");
          if (!targets.containsKey(meta.getString("uri"))) {
            String actual = readableHash(meta, overwrite);
            String backup = actual.equals(rawHash) ? "original" : "original-" + targets.size();
            if (!backup.equals("original")) {
              media.checkSpace(asset.getLong("size") + 128L * 1024 * 1024);
              if (new StatFs(dir.getPath()).getAvailableBytes()
                  < asset.getLong("size") + 128L * 1024 * 1024) throw new IOException("内部旧版备份空间不足");
              try (InputStream in = readable(meta, overwrite);
                  FileOutputStream out = new FileOutputStream(new File(dir, backup))) {
                transfer(in, out);
                out.getFD().sync();
              }
              if (!fileHash(new File(dir, backup)).equals(actual))
                throw new IOException("原件备份过程中变化，停止覆盖");
            }
            meta.put("old_hash", actual).put("backup", backup);
            targets.put(meta.getString("uri"), meta);
          }
        }
        for (JSONObject target : targets.values()) {
          List<JSONObject> reads =
              store.query(
                  "SELECT raw_hash FROM logical_reads WHERE uri=?", target.getString("uri"));
          if (!reads.isEmpty()) target.put("logical_raw_hash", reads.get(0).getString("raw_hash"));
        }
        p.put("targets", new JSONArray(targets.values()))
            .put("raw_hash", rawHash)
            .put("old_hash", oldHash)
            .put("mime", mime);
        File output = new File(dir, "edited");
        Bitmap bitmap = decode(ImageDecoder.createSource(old), rect, false);
        try (FileOutputStream out = new FileOutputStream(output)) {
          if (!bitmap.compress(
              mime.equals("image/jpeg") ? Bitmap.CompressFormat.JPEG : Bitmap.CompressFormat.PNG,
              95,
              out)) throw new IOException("无法编码裁剪结果");
          out.getFD().sync();
          p.put("width", bitmap.getWidth()).put("height", bitmap.getHeight());
        } finally {
          bitmap.recycle();
        }
        p.put("new_hash", fileHash(output))
            .put("new_size", output.length())
            .put("phase", "prepared");
        save(tid, p, "paused", "");
        return store.query("SELECT * FROM tasks WHERE id=?", tid).get(0);
      } catch (Exception failure) {
        save(tid, p, "paused", TransferEngine.friendly(failure));
        throw failure;
      }
    } finally {
      LOCK.unlock();
    }
  }

  void save(String id, JSONObject p, String state, String error) {
    ContentValues v = new ContentValues();
    v.put("payload", p.toString());
    v.put("state", state);
    v.put("error", error);
    v.put("updated", System.currentTimeMillis());
    store.getWritableDatabase().update("tasks", v, "id=?", new String[] {id});
  }

  List<Uri> permissionUris(JSONObject p) throws Exception {
    List<Uri> result = new ArrayList<>();
    if (!p.getBoolean("overwrite")) return result;
    JSONArray rows = p.getJSONArray("targets");
    for (int i = 0; i < rows.length(); i++) {
      JSONObject meta = rows.getJSONObject(i);
      if (!context.getPackageName().equals(meta.getString("owner")))
        result.add(Uri.parse(meta.getString("uri")));
    }
    return result;
  }

  void unchanged(JSONObject recorded) throws Exception {
    JSONObject structural = new JSONObject(recorded.toString());
    structural.remove("old_hash");
    structural.remove("backup");
    structural.remove("logical_raw_hash");
    if (!metadata(recorded.getString("uri")).toString().equals(structural.toString()))
      throw new IOException("媒体位置、所有权或卷已改变；保留原件和备份");
  }

  boolean interruptedPrefix(JSONObject meta, JSONObject payload, File dir) throws Exception {
    if (!meta.getString("uri").equals(payload.optString("writing_uri"))) return false;
    String file = payload.optBoolean("writing_rollback") ? meta.getString("backup") : "edited";
    try (InputStream current = input(meta);
        InputStream expected = new FileInputStream(new File(dir, file))) {
      long count = 0;
      byte[] bytes = new byte[65536], wanted = new byte[65536];
      int n;
      while ((n = current.read(bytes)) != -1) {
        if (expected.readNBytes(wanted, 0, n) != n) return false;
        for (int i = 0; i < n; i++) if (wanted[i] != bytes[i]) return false;
        count += n;
      }
      return count < new File(dir, file).length();
    }
  }

  void checkpoint(String id, JSONObject p) throws Exception {
    ContentValues v = new ContentValues();
    v.put("payload", p.toString());
    v.put("updated", System.currentTimeMillis());
    if (Thread.currentThread().isInterrupted()
        || store
                .getWritableDatabase()
                .update("tasks", v, "id=? AND state='running'", new String[] {id})
            != 1) throw new InterruptedIOException("裁剪已暂停，文件与备份保留；从裁剪入口恢复");
  }

  void verifiedPhysical(JSONObject meta, String wanted) throws Exception {}

  void run(JSONObject task, boolean rollback) throws Exception {
    LOCK.lock();
    try {
      store.requireActive(task.getString("asset"));
      store.requireNoTrash();
      String tid = task.getString("id");
      if (store
          .query("SELECT error FROM tasks WHERE id=?", tid)
          .get(0)
          .getString("error")
          .startsWith("用户取消")) throw new IOException("裁剪已取消，不能由旧回调重新启动");
      JSONObject p =
          new JSONObject(
              store.query("SELECT payload FROM tasks WHERE id=?", tid).get(0).getString("payload"));
      if (!p.has("new_hash")) throw new IOException("裁剪准备未完成，可取消且原件不变");
      if (!p.getBoolean("overwrite")) {
        if (rollback) throw new IOException("另存结果不覆盖原件，无需回退");
        try {
          saveNew(task, p);
        } catch (Exception e) {
          save(tid, p, "paused", TransferEngine.friendly(e));
          throw e;
        }
        return;
      }
      if (!store.query("SELECT id FROM tasks WHERE state!='done' AND id!=? LIMIT 1", tid).isEmpty())
        throw new IOException("其他传输尚未结束，未继续裁剪");
      String entryState =
          store.query("SELECT state FROM tasks WHERE id=?", tid).get(0).getString("state");
      JSONObject entryPayload = new JSONObject(p.toString());
      File dir = directory(tid), input = new File(dir, rollback ? "original" : "edited");
      String targetHash = p.getString(rollback ? "raw_hash" : "new_hash");
      JSONArray rows = p.getJSONArray("targets");
      try {
        store.getWritableDatabase().beginTransaction();
        try {
          if (!store
              .query("SELECT id FROM tasks WHERE state!='done' AND id!=? LIMIT 1", tid)
              .isEmpty()) throw new IOException("其他操作尚未结束，保留旧版");
          save(tid, p, "paused", "");
          store.getWritableDatabase().setTransactionSuccessful();
        } finally {
          store.getWritableDatabase().endTransaction();
        }
        Set<String> currentUris = new HashSet<>();
        currentUris.add(store.asset(task.getString("asset")).getString("uri"));
        for (JSONObject row :
            store.query("SELECT uri FROM copies WHERE asset=?", task.getString("asset")))
          currentUris.add(row.getString("uri"));
        Set<String> recordedUris = new HashSet<>();
        for (int i = 0; i < p.getJSONArray("targets").length(); i++)
          recordedUris.add(p.getJSONArray("targets").getJSONObject(i).getString("uri"));
        if (!currentUris.equals(recordedUris)) throw new IOException("副本归属URI已变化，不覆盖旧位置；保留备份");
        if (!store.groups(task.getString("asset")).equals(Store.strings(p.getJSONArray("groups"))))
          throw new IOException("分组已改变，保留备份");
        if (!fileHash(input).equals(targetHash)) throw new IOException("私有备份校验失败，不写任何副本");
        // Preflight every target, including system-granted writable handles, before first
        // truncation.
        for (int i = 0; i < rows.length(); i++) {
          JSONObject meta = rows.getJSONObject(i);
          unchanged(meta);
          if (!fileHash(new File(dir, meta.getString("backup"))).equals(meta.getString("old_hash")))
            throw new IOException("副本旧版备份损坏，未开始写入");
          String actual = hash(meta);
          if (!actual.equals(meta.getString("old_hash"))
              && !actual.equals(p.getString("new_hash"))
              && !interruptedPrefix(meta, p, dir))
            throw new IOException("未知外部改写或中断半写冲突，未自动覆盖；原件备份保留在应用内");
          try (ParcelFileDescriptor fd =
              context
                  .getContentResolver()
                  .openFileDescriptor(Uri.parse(meta.getString("uri")), "rw")) {
            if (fd == null) throw new IOException("写入授权失效");
          }
        }
      } catch (Exception preflight) {
        save(
            tid,
            entryPayload,
            entryState.equals("done") ? "done" : "paused",
            TransferEngine.friendly(preflight));
        throw preflight;
      }
      p.put("phase", rollback ? "restoring" : "writing");
      save(tid, p, "running", "");
      try {
        for (int i = 0; i < rows.length(); i++) {
          checkpoint(tid, p);
          JSONObject meta = rows.getJSONObject(i);
          unchanged(meta);
          String actual = hash(meta);
          String wanted = rollback ? meta.getString("old_hash") : targetHash;
          File source = rollback ? new File(dir, meta.getString("backup")) : input;
          if (!fileHash(source).equals(wanted)) throw new IOException("该副本旧版备份损坏，未写入");
          if (actual.equals(wanted)) {
            verifiedPhysical(meta, wanted);
            if (meta.getString("uri").equals(p.optString("writing_uri"))) {
              p.remove("writing_uri");
              checkpoint(tid, p);
            }
            continue;
          }
          if (!actual.equals(rollback ? p.getString("new_hash") : meta.getString("old_hash"))
              && !interruptedPrefix(meta, p, dir)) throw new IOException("副本发生并发变化，已停止并保留备份");
          p.put("writing_uri", meta.getString("uri")).put("writing_rollback", rollback);
          checkpoint(tid, p);
          try (InputStream in = new FileInputStream(source);
              ParcelFileDescriptor fd =
                  context
                      .getContentResolver()
                      .openFileDescriptor(Uri.parse(meta.getString("uri")), "rwt")) {
            if (fd == null) throw new IOException("系统拒绝写入");
            try (FileOutputStream out = new FileOutputStream(fd.getFileDescriptor())) {
              transfer(in, out);
              out.flush();
              out.getFD().sync();
            }
          }
          if (!hash(meta).equals(wanted)) throw new IOException("写后校验失败，保留备份和恢复记录");
          verifiedPhysical(meta, wanted);
          p.remove("writing_uri");
          checkpoint(tid, p);
        }
        for (int i = 0; i < rows.length(); i++)
          if (!hash(rows.getJSONObject(i))
              .equals(rollback ? rows.getJSONObject(i).getString("old_hash") : targetHash))
            throw new IOException("提交前副本版本变化，已保留备份");
        store.getWritableDatabase().beginTransaction();
        try {
          checkpoint(tid, p);
          store
              .getWritableDatabase()
              .execSQL(
                  "UPDATE assets SET hash=?,size=?,mime=?,available=1 WHERE id=?",
                  new Object[] {
                    rollback ? p.getString("old_hash") : targetHash,
                    input.length(),
                    p.getString("mime"),
                    task.getString("asset")
                  });
          store
              .getWritableDatabase()
              .execSQL(
                  "UPDATE copies SET content_hash=? WHERE asset=?",
                  new Object[] {
                    rollback ? p.getString("old_hash") : targetHash, task.getString("asset")
                  });
          for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            store
                .getWritableDatabase()
                .delete("logical_reads", "uri=?", new String[] {row.getString("uri")});
            if (rollback && row.has("logical_raw_hash"))
              store
                  .getWritableDatabase()
                  .execSQL(
                      "INSERT OR REPLACE INTO logical_reads VALUES (?,?)",
                      new Object[] {row.getString("uri"), row.getString("logical_raw_hash")});
          }
          JSONObject completed =
              new JSONObject(p.toString()).put("phase", rollback ? "restored" : "complete");
          save(tid, completed, "done", rollback ? "已恢复旧版，原ID和归属保留" : "");
          store.getWritableDatabase().setTransactionSuccessful();
        } finally {
          store.getWritableDatabase().endTransaction();
        }
      } catch (Exception failure) {
        save(tid, p, "paused", TransferEngine.friendly(failure));
        throw failure;
      }
    } finally {
      LOCK.unlock();
    }
  }

  private void saveNew(JSONObject task, JSONObject p) throws Exception {
    String tid = task.getString("id");
    save(tid, p, "running", "");
    File output = new File(directory(tid), "edited");
    if (!fileHash(output).equals(p.getString("new_hash"))) throw new IOException("裁剪输出校验失败");
    if (!p.has("new_id")) {
      p.put("new_id", UUID.randomUUID().toString())
          .put("new_name", p.optString("new_name", "crop-" + tid.substring(0, 8) + ".png"));
      checkpoint(tid, p);
    }
    String id = p.getString("new_id");
    JSONArray groups = p.getJSONArray("groups");
    if (groups.length() == 0) groups = new JSONArray().put("");
    if (!p.has("created")) p.put("created", new JSONArray());
    JSONArray created = p.getJSONArray("created");
    for (int i = 0; i < groups.length(); i++) {
      checkpoint(tid, p);
      JSONObject entry;
      if (i < created.length()) entry = created.getJSONObject(i);
      else {
        Uri uri =
            media.create(
                p.getString("new_name"), p.optString("new_mime", "image/png"), groups.getString(i));
        entry = new JSONObject().put("uri", uri.toString()).put("group", groups.getString(i));
        created.put(entry);
        checkpoint(tid, p);
      }
      Uri uri = Uri.parse(entry.getString("uri"));
      boolean pending;
      try (Cursor c =
          context
              .getContentResolver()
              .query(uri, new String[] {"is_pending", "owner_package_name"}, null, null, null)) {
        if (c == null || !c.moveToFirst() || !context.getPackageName().equals(c.getString(1)))
          throw new IOException("另存副本已变化，保留记录");
        pending = c.getInt(0) == 1;
      }
      if (pending) {
        try (InputStream in = new FileInputStream(output);
            OutputStream out = context.getContentResolver().openOutputStream(uri, "wt")) {
          if (out == null) throw new IOException("无法写入新素材");
          transfer(in, out);
        }
      }
      try (InputStream in = context.getContentResolver().openInputStream(uri)) {
        if (in == null || !Core.hash(in).sha256().equals(p.getString("new_hash")))
          throw new IOException("另存内容被外部修改，拒绝覆盖");
      }
    }
    for (int i = 0; i < created.length(); i++)
      media.publish(Uri.parse(created.getJSONObject(i).getString("uri")));
    store.getWritableDatabase().beginTransaction();
    try {
      checkpoint(tid, p);
      store
          .getWritableDatabase()
          .execSQL(
              "INSERT OR IGNORE INTO assets(id,uri,name,mime,size,hash,tags) VALUES"
                  + " (?,?,?,?,?,?,?)",
              new Object[] {
                id,
                created.getJSONObject(0).getString("uri"),
                p.getString("new_name"),
                p.optString("new_mime", "image/png"),
                output.length(),
                p.getString("new_hash"),
                p.getJSONObject("asset_snapshot").getString("tags")
              });
      for (int i = 0; i < created.length(); i++) {
        JSONObject row = created.getJSONObject(i);
        store
            .getWritableDatabase()
            .execSQL(
                "INSERT OR IGNORE INTO copies(asset,group_name,uri,state,content_hash,managed)"
                    + " VALUES (?,?,?,'ready',?,1)",
                new Object[] {
                  id, row.getString("group"), row.getString("uri"), p.getString("new_hash")
                });
      }
      save(tid, new JSONObject(p.toString()).put("phase", "complete"), "done", "");
      store.getWritableDatabase().setTransactionSuccessful();
    } finally {
      store.getWritableDatabase().endTransaction();
    }
  }

  void cancel(String tid) throws Exception {
    if (!LOCK.tryLock()) throw new IOException("裁剪操作尚在执行，请稍后从恢复入口取消；未丢弃记录");
    try {
      JSONObject task = store.query("SELECT * FROM tasks WHERE id=?", tid).get(0),
          p = new JSONObject(task.getString("payload"));
      if (!Set.of("preparing", "prepared").contains(p.getString("phase")) || p.has("created"))
        throw new IOException("已开始写入，不能丢弃恢复记录；可继续或回退旧版");
      save(tid, p, "done", "用户取消裁剪，原件不变");
    } finally {
      LOCK.unlock();
    }
  }
}
