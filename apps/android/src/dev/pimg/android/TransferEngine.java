package dev.pimg.android;

import android.app.*;
import android.app.job.*;
import android.content.*;
import android.net.*;
import android.os.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.HttpsURLConnection;
import org.json.*;

final class TransferEngine {
  private final Context context;

  TransferEngine(Context context) {
    this.context = context;
  }

  void runQueue(Store store, boolean local) {
    try {
      store
          .getWritableDatabase()
          .execSQL(
              "UPDATE tasks SET state='queued' WHERE state='running' AND "
                  + (local
                      ? "type IN ('copy','remove','rename')"
                      : "type NOT IN"
                            + " ('copy','remove','rename','auto_upload','crop','audio_edit','video_edit','trash')"));
      Set<String> indexed = new HashSet<>();
      while (!Thread.currentThread().isInterrupted()) {
        List<JSONObject> next =
            store.query(
                "SELECT * FROM tasks WHERE state='queued' AND "
                    + (local
                        ? "type IN ('copy','remove','rename')"
                        : "type NOT IN"
                              + " ('copy','remove','rename','auto_upload','crop','audio_edit','video_edit','trash')")
                    + " ORDER BY updated LIMIT 1");
        if (next.isEmpty()) return;
        JSONObject task = next.get(0);
        if (Thread.currentThread().isInterrupted()) return;
        String id = task.getString("id");
        JSONObject payload = new JSONObject(task.getString("payload"));
        android.content.ContentValues claim = new android.content.ContentValues();
        claim.put("state", "running");
        if (store
                .getWritableDatabase()
                .update("tasks", claim, "id=? AND state='queued'", new String[] {id})
            != 1) continue;
        try {
          String type = task.getString("type");
          Media media = new Media(context, store);
          if (type.equals("copy")) media.copy(task.getString("asset"), payload.getString("group"));
          else if (type.equals("remove")) new GroupRemoval(context, store).run(task, payload);
          else if (type.equals("rename")) new GroupRename(context, store).run(task, payload);
          else {
            store.requireNoRename();
            Api api = new Api(context, task.getString("origin"));
            if (type.equals("upload")) {
              if (!indexed.contains(api.origin)) {
                api.index(store);
                indexed.add(api.origin);
              }
              upload(store, media, api, task, payload);
            } else if (type.equals("download")) download(store, media, api, task, payload);
            else throw new IOException("未知任务类型");
          }
          store.task(id, "done", payload, "");
        } catch (Exception e) {
          store.task(
              id,
              Thread.currentThread().isInterrupted() ? "queued" : "failed",
              payload,
              friendly(e));
        }
        context.sendBroadcast(
            new Intent("dev.pimg.android.REFRESH").setPackage(context.getPackageName()));
      }
    } catch (Exception ignored) {
      /* Queue records survive a job failure; UI can retry. No session data is logged. */
    }
  }

  static String friendly(Exception e) {
    if (e instanceof Api.Failure) return e.getMessage();
    if (e instanceof javax.net.ssl.SSLException) return "TLS证书核验失败；请核对地址和可信CA，不可跳过校验";
    if (e instanceof SecurityException) return "系统媒体权限不足，请重新授权";
    if (e instanceof java.net.SocketTimeoutException) return "连接超时，已确认进度保留";
    if (e instanceof IOException || e instanceof IllegalArgumentException)
      return e.getMessage() == null ? "读取或传输失败" : e.getMessage();
    return "操作未完成（" + e.getClass().getSimpleName() + "），可保留队列后重试";
  }

  void upload(Store store, Media media, Api api, JSONObject task, JSONObject payload)
      throws Exception {
    store.requireNoRename();
    store.requireActive(task.getString("asset"));
    String taskId = task.getString("id");
    JSONObject asset = store.asset(task.getString("asset"));
    Core.Hashes hashes;
    if (!store
        .query(
            "SELECT id FROM tasks WHERE asset=? AND type IN ('copy','remove','rename') AND"
                + " state!='done' LIMIT 1",
            asset.getString("id"))
        .isEmpty()) throw new IOException("请先完成此素材的本地分组任务，再重试上传");
    for (String group : store.groups(asset.getString("id")))
      media.copy(asset.getString("id"), group);
    try (InputStream in = media.open(asset)) {
      hashes = Core.hash(in);
    }
    if (hashes.size() <= 0 || hashes.size() > Core.MAX_UPLOAD)
      throw new IOException("NAS目前只支持0至2 GiB的非空文件");
    if (payload.has("sha256") && !payload.getString("sha256").equals(hashes.sha256()))
      throw new IOException("本地素材在上传后发生变化，暂停以避免混合版本");
    payload.put("sha256", hashes.sha256());
    store.task(taskId, "running", payload, "");
    String remoteId = payload.optString("remote_id", "");
    if (remoteId.isEmpty()) {
      List<JSONObject> matches =
          store.query(
              "SELECT id FROM remote WHERE origin=? AND hash=?", api.origin, hashes.sha256());
      if (!matches.isEmpty()) {
        JSONObject current = api.json("GET", "/api/assets/" + matches.get(0).getString("id"), null);
        if (current.getString("sha256").equals(hashes.sha256())) remoteId = current.getString("id");
      }
    }
    if (remoteId.isEmpty()) {
      JSONObject upload;
      try {
        if (payload.has("upload_id"))
          upload = api.json("GET", "/api/uploads/" + payload.getString("upload_id"), null);
        else
          upload =
              api.json(
                  "POST",
                  "/api/uploads",
                  new JSONObject()
                      .put("client_key", payload.optString("client_key", taskId))
                      .put("name", Core.safeFilename(asset.getString("name")))
                      .put("size", hashes.size())
                      .put("hashes", new JSONArray(hashes.chunks())));
      } catch (Api.Failure e) {
        if (e.code == 410 || e.code == 404) {
          payload.remove("upload_id");
          payload.put("client_key", UUID.randomUUID().toString());
          store.task(taskId, "running", payload, "");
          throw new IOException("上传回执已过期；重试会创建新任务");
        }
        throw e;
      }
      String uploadId = upload.getString("id");
      payload.put("upload_id", uploadId);
      store.task(taskId, "running", payload, "");
      if (upload.getString("state").equals("uploading")) {
        long offset = upload.getLong("offset");
        try (InputStream in = media.open(asset)) {
          Core.skipFully(in, offset);
          while (offset < hashes.size()) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("任务已暂停");
            byte[] chunk = in.readNBytes((int) Math.min(Core.CHUNK, hashes.size() - offset));
            if (chunk.length != (int) Math.min(Core.CHUNK, hashes.size() - offset))
              throw new IOException("本地文件长度已改变");
            upload =
                api.bytes(
                    "PUT",
                    "/api/uploads/" + uploadId + "?offset=" + offset,
                    chunk,
                    "application/octet-stream");
            offset = upload.getLong("offset");
            payload.put("offset", offset);
            store.task(taskId, "running", payload, "");
          }
        }
      }
      if (!upload.getString("state").equals("complete"))
        upload = api.json("POST", "/api/uploads/" + uploadId + "/complete", new JSONObject());
      JSONObject result =
          upload.has("result") && !upload.isNull("result")
              ? upload.getJSONObject("result")
              : upload;
      remoteId = result.getJSONObject("asset").getString("id");
      payload.put("remote_id", remoteId);
      store.task(taskId, "running", payload, "");
    }
    payload.put("remote_id", remoteId);
    store.task(taskId, "running", payload, "");
    JSONObject confirmed = api.json("GET", "/api/assets/" + remoteId, null);
    if (!confirmed.getString("sha256").equals(hashes.sha256())) {
      payload.remove("remote_id");
      payload.remove("upload_id");
      payload.put("client_key", UUID.randomUUID().toString());
      store.task(taskId, "running", payload, "");
      throw new IOException("远端原件已变化；重试将重新比较本地版本");
    }
    // Current metadata is read after content commit. Remote membership is always append-only.
    api.merge(
        remoteId,
        hashes.sha256(),
        store.groups(asset.getString("id")),
        Store.strings(new JSONArray(store.asset(asset.getString("id")).getString("tags"))));
    store
        .getWritableDatabase()
        .execSQL(
            "UPDATE assets SET hash=? WHERE id=?",
            new Object[] {hashes.sha256(), asset.getString("id")});
    JSONObject current = api.json("GET", "/api/assets/" + remoteId, null);
    store
        .getWritableDatabase()
        .execSQL(
            "INSERT OR REPLACE INTO remote VALUES (?,?,?,?)",
            new Object[] {api.origin, remoteId, hashes.sha256(), current.toString()});
  }

  void download(Store store, Media media, Api api, JSONObject task, JSONObject payload)
      throws Exception {
    store.requireNoRename();
    String taskId = task.getString("id");
    if (!store
        .query("SELECT id FROM tasks WHERE type='remove' AND state!='done' LIMIT 1")
        .isEmpty()) throw new IOException("先完成本地移除分组，再下载素材");
    JSONObject remote = payload.getJSONObject("remote");
    String hash = remote.getString("sha256");
    String localId = payload.optString("local_id", "");
    if (localId.isEmpty()) {
      List<JSONObject> matches =
          store.query("SELECT id FROM assets WHERE hash=? AND available=1 AND trashed=0", hash);
      // Confirm bytes before reusing a gallery record that may have changed externally.
      for (JSONObject match : matches) {
        try (InputStream in = media.open(store.asset(match.getString("id")))) {
          if (Core.hash(in).sha256().equals(hash)) {
            localId = match.getString("id");
            break;
          }
        }
      }
    }
    if (localId.isEmpty()) {
      String uriString = payload.optString("uri", "");
      Uri uri;
      if (uriString.isEmpty()) {
        media.checkSpace(remote.getLong("size"));
        uri =
            media.create(
                remote.getString("name"),
                remote.getString("mime"),
                payload.getJSONArray("groups").length() > 0
                    ? payload.getJSONArray("groups").getString(0)
                    : "未分组");
        payload.put("uri", uri.toString());
        store.task(taskId, "running", payload, "");
      } else uri = Uri.parse(uriString);
      long offset = 0;
      try (ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(uri, "rw")) {
        if (fd == null) throw new IOException("下载暂存文件不可用");
        if (payload.optBoolean("reset", false)) {
          try (FileOutputStream out = new FileOutputStream(fd.getFileDescriptor())) {
            out.getChannel().truncate(0);
          }
          payload.remove("reset");
          store.task(taskId, "running", payload, "");
        } else offset = Math.max(0, fd.getStatSize());
      }
      if (offset > remote.getLong("size")) throw new IOException("本地暂存长度异常");
      media.checkSpace(remote.getLong("size") - offset);
      if (offset < remote.getLong("size")) {
        HttpsURLConnection c =
            api.connection(
                "/api/assets/" + remote.getString("id") + "/original?content=" + hash, "GET");
        c.setRequestProperty("Accept-Encoding", "identity");
        if (offset > 0) c.setRequestProperty("Range", "bytes=" + offset + "-");
        try {
          int status = c.getResponseCode();
          if (status != (offset > 0 ? 206 : 200)) throw Api.failure(status);
          if (offset > 0
              && !Objects.equals(
                  c.getHeaderField("Content-Range"),
                  "bytes "
                      + offset
                      + "-"
                      + (remote.getLong("size") - 1)
                      + "/"
                      + remote.getLong("size"))) throw new IOException("下载断点响应不匹配");
          try (InputStream in = c.getInputStream();
              OutputStream out =
                  context.getContentResolver().openOutputStream(uri, offset > 0 ? "wa" : "wt")) {
            if (out == null) throw new IOException("无法写入下载文件");
            byte[] buffer = new byte[65536];
            int n;
            while ((n = in.read(buffer)) != -1) {
              if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("任务已暂停");
              if (offset + n > remote.getLong("size")) throw new IOException("下载超过已确认长度");
              out.write(buffer, 0, n);
              offset += n;
            }
          }
        } finally {
          c.disconnect();
        }
      }
      Core.Hashes checked;
      try (InputStream in = context.getContentResolver().openInputStream(uri)) {
        if (in == null) throw new IOException("下载不可读");
        checked = Core.hash(in);
      }
      if (checked.size() != remote.getLong("size")) throw new IOException("下载未完成，重试将从已保存位置继续");
      if (!checked.sha256().equals(hash)) {
        payload.put("reset", true);
        store.task(taskId, "running", payload, "");
        throw new IOException("下载SHA-256校验失败，下次重试将重新下载");
      }
      localId = UUID.randomUUID().toString();
      payload.put("local_id", localId);
      store.getWritableDatabase().beginTransaction();
      try {
        store
            .getWritableDatabase()
            .execSQL(
                "INSERT INTO assets(id,uri,name,mime,size,hash,tags,available) VALUES"
                    + " (?,?,?,?,?,?,?,0)",
                new Object[] {
                  localId,
                  uri.toString(),
                  remote.getString("name"),
                  remote.getString("mime"),
                  remote.getLong("size"),
                  hash,
                  remote.getJSONArray("tags").toString()
                });
        store.task(taskId, "running", payload, "");
        store.getWritableDatabase().setTransactionSuccessful();
      } finally {
        store.getWritableDatabase().endTransaction();
      }
    }
    payload.put("local_id", localId);
    store.task(taskId, "running", payload, "");
    store.requireNoRemoval(localId);
    JSONObject local = store.asset(localId);
    try (InputStream current = media.open(local)) {
      Core.Hashes actual = Core.hash(current);
      if (!actual.sha256().equals(hash) || actual.size() != remote.getLong("size"))
        throw new IOException("本地下载原件在完成前被修改，已停止以保护版本");
    }
    List<String> tags =
        Core.union(
            Store.strings(new JSONArray(local.getString("tags"))),
            Store.strings(remote.getJSONArray("tags")));
    if (tags.size() > 50) throw new IOException("本地和远端标签合并超过50个，请先整理标签");
    store
        .getWritableDatabase()
        .execSQL(
            "UPDATE assets SET tags=? WHERE id=?",
            new Object[] {new JSONArray(tags).toString(), localId});
    if (payload.has("uri")) {
      media.publish(Uri.parse(payload.getString("uri")));
      JSONArray groups = payload.getJSONArray("groups");
      if (groups.length() > 0) {
        store
            .getWritableDatabase()
            .execSQL(
                "INSERT OR IGNORE INTO groups_table VALUES (?)",
                new Object[] {groups.getString(0)});
        store
            .getWritableDatabase()
            .execSQL(
                "INSERT OR IGNORE INTO copies(asset,group_name,uri,state,content_hash,managed)"
                    + " VALUES (?,?,?,'ready',?,1)",
                new Object[] {localId, groups.getString(0), payload.getString("uri"), hash});
      }
    }
    store
        .getWritableDatabase()
        .execSQL("UPDATE assets SET available=1 WHERE id=?", new Object[] {localId});
    JSONArray names = payload.getJSONArray("groups");
    for (int i = 0; i < names.length(); i++) media.copy(localId, names.getString(i));
  }
}
