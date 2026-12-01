package dev.pimg.android;

import android.Manifest;
import android.app.job.*;
import android.content.*;
import android.database.Cursor;
import android.net.*;
import android.os.*;
import android.provider.MediaStore;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.json.*;

/** Explicitly opted-in, bounded background upload; never schedules UIDT work. */
final class AutoUpload {
  static final int JOB = 11210, CHECK = 11211;
  static final Object LOCK = new Object();

  static final class Blocked extends IOException {
    Blocked(String message) {
      super(message);
    }
  }

  final Context context;
  final Store store;
  private Network jobNetwork;

  AutoUpload(Context c, Store s) {
    context = c;
    store = s;
  }

  JSONObject state() throws Exception {
    List<JSONObject> rows = store.query("SELECT payload FROM auto_state WHERE id=1");
    return rows.isEmpty()
        ? new JSONObject().put("enabled", false).put("status", "默认关闭")
        : new JSONObject(rows.get(0).getString("payload"));
  }

  static String digest(String s) throws Exception {
    return Core.hex(
        MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
  }

  String ca(String origin) throws Exception {
    return digest(context.getSharedPreferences("settings", 0).getString("ca:" + origin, ""));
  }

  void permissions(JSONObject c) throws Exception {
    for (String type : Store.strings(c.getJSONArray("types"))) {
      String p =
          type.equals("image/")
              ? Manifest.permission.READ_MEDIA_IMAGES
              : type.equals("video/")
                  ? Manifest.permission.READ_MEDIA_VIDEO
                  : Manifest.permission.READ_MEDIA_AUDIO;
      boolean selected =
          !type.equals("audio/")
              && context.checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                  == 0;
      if (context.checkSelfPermission(p) != 0 && !selected)
        throw new SecurityException("自动上传所选媒体类型权限不足；请授权后重新确认启用");
    }
  }

  void enable(
      String origin, List<String> sources, List<String> types, boolean unmetered, boolean charging)
      throws Exception {
    synchronized (LOCK) {
      origin = Core.origin(origin);
      if (!origin.equals(context.getSharedPreferences("settings", 0).getString("origin", "")))
        throw new IOException("连接地址已变化，请重新打开自动上传设置");
      if (new Secrets(context).read(origin).isEmpty()) throw new IOException("请先登录此精确NAS地址");
      if (sources.isEmpty() || types.isEmpty()) throw new IOException("至少选择一个原相册和一种媒体类型");
      for (String source : sources)
        if (store.query("SELECT source FROM album_map WHERE source=?", source).isEmpty())
          throw new IOException("源相册已变化，请刷新后重新选择");
      for (String type : types)
        if (!List.of("image/", "video/", "audio/").contains(type)) throw new IOException("媒体类型无效");
      sources = new ArrayList<>(sources);
      types = new ArrayList<>(types);
      Collections.sort(sources);
      Collections.sort(types);
      JSONObject policy =
          new JSONObject()
              .put("origin", origin)
              .put("sources", new JSONArray(sources))
              .put("types", new JSONArray(types))
              .put("unmetered", unmetered)
              .put("charging", charging)
              .put("ca", ca(origin));
      permissions(policy);
      store.requireNoRename();
      String key = digest(policy.toString());
      JSONObject old = state();
      boolean same = key.equals(old.optString("policy"));
      JSONObject next =
          new JSONObject(policy.toString())
              .put("policy", key)
              .put("token", UUID.randomUUID().toString())
              .put("enabled", true)
              .put("cursor", same ? old.optString("cursor") : "")
              .put("status", "已启用，等待系统满足条件调度（非实时）");
      store.getWritableDatabase().beginTransaction();
      try {
        if (!same)
          store
              .getWritableDatabase()
              .execSQL(
                  "UPDATE tasks SET state='done',error='用户取消：自动上传策略已更换；旧断点保留但不再执行' WHERE"
                      + " type='auto_upload' AND state!='done'");
        else
          store
              .getWritableDatabase()
              .execSQL(
                  "UPDATE tasks SET"
                      + " state='queued',error='',payload=json_set(payload,'$.auto_token',?) WHERE"
                      + " type='auto_upload' AND state IN ('queued','failed','paused','running')"
                      + " AND json_extract(payload,'$.auto_token')=?",
                  new Object[] {next.getString("token"), old.getString("token")});
        store
            .getWritableDatabase()
            .execSQL(
                "INSERT OR REPLACE INTO auto_state VALUES (1,?)", new Object[] {next.toString()});
        store.getWritableDatabase().setTransactionSuccessful();
      } finally {
        store.getWritableDatabase().endTransaction();
      }
      try {
        schedule(false);
      } catch (Exception e) {
        disable("系统未接受调度，请重新确认启用");
        throw e;
      }
    }
  }

  void disable(String reason) throws Exception {
    synchronized (LOCK) {
      store.getWritableDatabase().beginTransaction();
      try {
        store
            .getWritableDatabase()
            .execSQL(
                "UPDATE auto_state SET"
                    + " payload=json_set(payload,'$.enabled',json('false'),'$.status',?) WHERE"
                    + " id=1",
                new Object[] {reason});
        store
            .getWritableDatabase()
            .execSQL(
                "UPDATE tasks SET state='paused',error=? WHERE type='auto_upload' AND"
                    + " state!='done'",
                new Object[] {reason});
        store.getWritableDatabase().setTransactionSuccessful();
      } finally {
        store.getWritableDatabase().endTransaction();
      }
      context.getSystemService(JobScheduler.class).cancel(JOB);
      context.getSystemService(JobScheduler.class).cancel(CHECK);
    }
  }

  void discard() throws Exception {
    synchronized (LOCK) {
      disable("用户关闭并取消自动待办；已提交远端素材不撤回");
      store
          .getWritableDatabase()
          .execSQL(
              "UPDATE tasks SET state='done',error='用户取消：自动待办已取消，远端已提交文件保留' WHERE"
                  + " type='auto_upload' AND state!='done'");
    }
  }

  void schedule(boolean now) throws Exception {
    JSONObject c = state();
    if (!c.optBoolean("enabled")) throw new IOException("自动上传已关闭，请先确认启用");
    PersistableBundle extra = new PersistableBundle();
    extra.putString("token", c.getString("token"));
    JobInfo.Builder b =
        new JobInfo.Builder(now ? CHECK : JOB, new ComponentName(context, AutoUploadService.class))
            .setRequiredNetworkType(
                c.getBoolean("unmetered")
                    ? JobInfo.NETWORK_TYPE_UNMETERED
                    : JobInfo.NETWORK_TYPE_ANY)
            .setRequiresCharging(c.getBoolean("charging"))
            .setRequiresBatteryNotLow(true)
            .setExtras(extra);
    if (!now) b.setPeriodic(15 * 60 * 1000L).setPersisted(true);
    if (context.getSystemService(JobScheduler.class).schedule(b.build())
        != JobScheduler.RESULT_SUCCESS) throw new IOException("系统暂不允许后台任务，请稍后重新启用");
  }

  void status(String token, String text) {
    store
        .getWritableDatabase()
        .execSQL(
            "UPDATE auto_state SET payload=json_set(payload,'$.status',?) WHERE id=1 AND"
                + " json_extract(payload,'$.token')=? AND json_extract(payload,'$.enabled')=1",
            new Object[] {text, token});
  }

  JSONObject guard(String token) throws Exception {
    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("系统已停止本轮检查；断点保留");
    JSONObject c = state();
    if (!c.optBoolean("enabled") || !token.equals(c.optString("token")))
      throw new InterruptedIOException("自动上传已关闭或策略已更换");
    String origin = c.getString("origin");
    if (!origin.equals(context.getSharedPreferences("settings", 0).getString("origin", ""))
        || !ca(origin).equals(c.getString("ca"))) throw new Blocked("连接地址或可信CA已更改，请重新确认自动上传");
    permissions(c);
    ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
    NetworkCapabilities net =
        cm.getNetworkCapabilities(jobNetwork == null ? cm.getActiveNetwork() : jobNetwork);
    if (net == null
        || !net.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        || (c.getBoolean("unmetered")
            && !net.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)))
      throw new InterruptedIOException("等待所选网络条件");
    if (c.getBoolean("charging") && !context.getSystemService(BatteryManager.class).isCharging())
      throw new InterruptedIOException("等待充电条件");
    return c;
  }

  String sourceKey(String uri) throws Exception {
    Uri u = Uri.parse(uri);
    try (Cursor c =
        context
            .getContentResolver()
            .query(
                u,
                new String[] {"relative_path", "owner_package_name", "is_pending", "is_trashed"},
                null,
                null,
                null)) {
      if (c == null
          || !c.moveToFirst()
          || c.getInt(2) != 0
          || c.getInt(3) != 0
          || context.getPackageName().equals(c.getString(1)))
        throw new IOException("源相册素材不可访问或不再是原相册文件");
      return u.getPathSegments().get(0) + "\n" + c.getString(0);
    }
  }

  String contentKey(String uri) throws Exception {
    Uri u = Uri.parse(uri);
    try (Cursor c =
        context
            .getContentResolver()
            .query(
                u,
                new String[] {"generation_modified", "_size", "date_modified"},
                null,
                null,
                null)) {
      if (c == null || !c.moveToFirst()) throw new IOException("源素材权限已撤销或文件缺失");
      return MediaStore.getVersion(context, u.getPathSegments().get(0))
          + ":"
          + c.getLong(0)
          + ":"
          + c.getLong(1)
          + ":"
          + c.getLong(2);
    }
  }

  void sourceGuard(JSONObject config, JSONObject payload) throws Exception {
    String uri = payload.getString("source_uri");
    String mime = context.getContentResolver().getType(Uri.parse(uri));
    boolean selected = false;
    for (String type : Store.strings(config.getJSONArray("types")))
      if (mime != null && mime.startsWith(type)) selected = true;
    if (!selected) throw new IOException("源素材当前类型不在所选范围内");
    if (!Store.strings(config.getJSONArray("sources")).contains(sourceKey(uri)))
      throw new IOException("素材离开已选源相册，自动任务保留待处理");
    if (!contentKey(uri).equals(payload.getString("source_version")))
      throw new IOException("源素材在自动上传期间已变化，旧断点保留；重新启用后重新核对");
  }

  boolean remoteContains(String origin, JSONObject asset, Map<String, String> names)
      throws Exception {
    String hash = asset.optString("hash");
    if (hash.isEmpty()) return false;
    List<JSONObject> matches =
        store.query("SELECT data FROM remote WHERE origin=? AND hash=? LIMIT 1", origin, hash);
    if (matches.isEmpty()) return false;
    JSONObject remote = new JSONObject(matches.get(0).getString("data"));
    if (!Store.strings(remote.getJSONArray("tags"))
        .containsAll(Store.strings(new JSONArray(asset.getString("tags"))))) return false;
    List<String> ids = Store.strings(remote.getJSONArray("group_ids"));
    for (String group : store.groups(asset.getString("id"))) {
      String id = names.get(Core.groupKey(group));
      if (id == null || !ids.contains(id)) return false;
    }
    return true;
  }

  void run(String token) {
    run(token, null);
  }

  void run(String token, Network network) {
    jobNetwork = network;
    try {
      JSONObject c = guard(token);
      store.requireNoRename();
      store
          .getWritableDatabase()
          .execSQL(
              "UPDATE auto_state SET"
                  + " payload=json_set(payload,'$.last_start',?,'$.runs',coalesce(json_extract(payload,'$.runs'),0)+1)"
                  + " WHERE id=1 AND json_extract(payload,'$.token')=?",
              new Object[] {System.currentTimeMillis(), token});
      status(token, "正在读取索引与比较候选（每轮最多72个），系统可随时暂停");
      Media media = new Media(context, store);
      media.scanSelected(
          Store.strings(c.getJSONArray("sources")), Store.strings(c.getJSONArray("types")));
      guard(token);
      // Pending uploads survive process death. A stopped job never becomes a user-initiated job.
      store
          .getWritableDatabase()
          .execSQL(
              "UPDATE tasks SET state='queued' WHERE type='auto_upload' AND (state='running' OR"
                  + " (state='failed' AND json_extract(payload,'$.auto_retry')=1)) AND"
                  + " json_extract(payload,'$.auto_token')=?",
              new Object[] {token});
      Api api = new Api(context, c.getString("origin"), () -> guard(token), jobNetwork);
      api.index(store);
      Map<String, String> remoteGroups = new HashMap<>();
      JSONArray groupRows = api.json("GET", "/api/library", null).getJSONArray("groups");
      for (int i = 0; i < groupRows.length(); i++) {
        JSONObject row = groupRows.getJSONObject(i);
        remoteGroups.put(Core.groupKey(row.getString("name")), row.getString("id"));
      }
      String cursor = c.optString("cursor");
      List<JSONObject> candidates =
          store.query(
              "SELECT DISTINCT a.* FROM assets a JOIN copies cp ON cp.asset=a.id JOIN album_map m"
                  + " ON m.group_name=cp.group_name WHERE a.available=1 AND a.trashed=0 AND a.id>?"
                  + " AND m.source IN (SELECT value FROM json_each(?)) AND"
                  + " substr(a.mime,1,instr(a.mime,'/')) IN (SELECT value FROM json_each(?)) ORDER"
                  + " BY a.id LIMIT 72",
              cursor,
              c.getJSONArray("sources").toString(),
              c.getJSONArray("types").toString());
      for (JSONObject a : candidates) {
        c = guard(token);
        String id = a.getString("id");
        String uri = "";
        try {
          for (JSONObject cp :
              store.query(
                  "SELECT cp.uri,m.source FROM copies cp JOIN album_map m ON"
                      + " m.group_name=cp.group_name WHERE cp.asset=? AND m.source IN (SELECT value"
                      + " FROM json_each(?))",
                  id,
                  c.getJSONArray("sources").toString())) {
            uri = cp.getString("uri");
            break;
          }
          String version = contentKey(uri);
          String signature =
              digest(
                  version
                      + "\n"
                      + uri
                      + "\n"
                      + a.getString("tags")
                      + "\n"
                      + new JSONArray(store.groups(id)));
          if (store
                  .query(
                      "SELECT asset FROM auto_receipts WHERE origin=? AND asset=? AND signature=?",
                      c.getString("origin"),
                      id,
                      signature)
                  .isEmpty()
              || !remoteContains(c.getString("origin"), a, remoteGroups)) {
            JSONObject payload =
                new JSONObject()
                    .put("auto_token", token)
                    .put("source_uri", uri)
                    .put("source_version", version)
                    .put("auto_signature", signature);
            sourceGuard(c, payload);
            synchronized (LOCK) {
              guard(token);
              store
                  .getWritableDatabase()
                  .execSQL(
                      "UPDATE tasks SET state='done',error='源变化取消：保留旧断点记录，使用新的内容任务' WHERE"
                          + " type='auto_upload' AND asset=? AND state!='done' AND"
                          + " json_extract(payload,'$.auto_token')=? AND"
                          + " (json_extract(payload,'$.source_version')!=? OR"
                          + " json_extract(payload,'$.source_uri')!=?)",
                      new Object[] {id, token, version, uri});
              store.enqueue("auto_upload", id, c.getString("origin"), payload);
            }
          }
        } catch (IOException | SecurityException sourceFailure) {
          synchronized (LOCK) {
            guard(token);
            JSONObject failurePayload =
                new JSONObject()
                    .put("auto_token", token)
                    .put("source_uri", uri)
                    .put("source_version", "")
                    .put("auto_signature", "");
            store.enqueue("auto_upload", id, c.getString("origin"), failurePayload);
            for (JSONObject pending :
                store.query(
                    "SELECT id FROM tasks WHERE type='auto_upload' AND asset=? AND state!='done'"
                        + " AND json_extract(payload,'$.auto_token')=?",
                    id,
                    token))
              store.task(
                  pending.getString("id"), "failed", null, TransferEngine.friendly(sourceFailure));
          }
        }
        store
            .getWritableDatabase()
            .execSQL(
                "UPDATE auto_state SET payload=json_set(payload,'$.cursor',?) WHERE id=1 AND"
                    + " json_extract(payload,'$.token')=? AND json_extract(payload,'$.enabled')=1",
                new Object[] {id, token});
      }
      if (candidates.size() < 72)
        store
            .getWritableDatabase()
            .execSQL(
                "UPDATE auto_state SET payload=json_set(payload,'$.cursor','') WHERE id=1 AND"
                    + " json_extract(payload,'$.token')=?",
                new Object[] {token});

      for (int n = 0; n < 72; n++) {
        guard(token);
        List<JSONObject> next =
            store.query(
                "SELECT * FROM tasks WHERE type='auto_upload' AND state='queued' AND"
                    + " json_extract(payload,'$.auto_token')=? ORDER BY updated LIMIT 1",
                token);
        if (next.isEmpty()) break;
        JSONObject task = next.get(0), payload = new JSONObject(task.getString("payload"));
        String id = task.getString("id");
        ContentValues values = new ContentValues();
        values.put("state", "running");
        if (store
                .getWritableDatabase()
                .update("tasks", values, "id=? AND state='queued'", new String[] {id})
            != 1) continue;
        try {
          sourceGuard(guard(token), payload);

          try (InputStream in =
              context
                  .getContentResolver()
                  .openInputStream(Uri.parse(payload.getString("source_uri")))) {
            String hash = Core.hash(in).sha256();
            if (payload.has("sha256") && !hash.equals(payload.getString("sha256")))
              throw new IOException("本地内容变化；旧自动上传断点不能混用");
            payload.put("sha256", hash);
          }
          Api bound =
              new Api(
                  context,
                  task.getString("origin"),
                  () -> sourceGuard(guard(token), payload),
                  jobNetwork);
          new TransferEngine(context).upload(store, media, bound, task, payload);
          synchronized (LOCK) {
            sourceGuard(guard(token), payload);
            store.getWritableDatabase().beginTransaction();
            try {
              store
                  .getWritableDatabase()
                  .execSQL(
                      "INSERT OR REPLACE INTO auto_receipts VALUES (?,?,?)",
                      new Object[] {
                        task.getString("origin"),
                        task.getString("asset"),
                        payload.getString("auto_signature")
                      });
              store.task(id, "done", payload, "");
              store.getWritableDatabase().setTransactionSuccessful();
            } finally {
              store.getWritableDatabase().endTransaction();
            }
          }
        } catch (Exception failure) {
          boolean retry =
              failure instanceof java.net.SocketTimeoutException
                  || failure instanceof java.net.ConnectException
                  || failure instanceof java.net.UnknownHostException
                  || failure instanceof InterruptedIOException
                  || (failure instanceof Api.Failure
                      && (((Api.Failure) failure).code == 429
                          || ((Api.Failure) failure).code >= 500
                          || ((Api.Failure) failure).code == 410));
          payload.put("auto_retry", retry);
          store.task(
              id,
              Thread.currentThread().isInterrupted() ? "queued" : "failed",
              payload,
              TransferEngine.friendly(failure));
          if (retry
              || failure instanceof SecurityException
              || failure instanceof Blocked
              || (failure instanceof Api.Failure
                  && (((Api.Failure) failure).code == 401 || ((Api.Failure) failure).code == 403)))
            throw failure;
          // A changed or missing single source must not starve other selected media.
        }
      }
      long failed =
          store
              .query(
                  "SELECT count(*) AS n FROM tasks WHERE type='auto_upload' AND state='failed' AND"
                      + " json_extract(payload,'$.auto_token')=?",
                  token)
              .get(0)
              .getLong("n");
      status(token, "本轮检查完成（" + candidates.size() + "项）；" + failed + "项需处理，等待下次系统调度；详情见传输页");
    } catch (Exception failure) {
      try {
        String message = TransferEngine.friendly(failure);
        if (failure instanceof SecurityException
            || failure instanceof Blocked
            || (failure instanceof Api.Failure
                && (((Api.Failure) failure).code == 401 || ((Api.Failure) failure).code == 403))) {
          synchronized (LOCK) {
            if (token.equals(state().optString("token"))) disable(message + "；自动上传已关闭，需重新确认启用");
          }
        } else status(token, message + "；断点保留，可在自动上传中重新确认恢复");
      } catch (Exception ignored) {
        /* Durable task/config remain available. */
      }
    } finally {
      store
          .getWritableDatabase()
          .execSQL(
              "UPDATE auto_state SET payload=json_set(payload,'$.last_end',?) WHERE id=1 AND"
                  + " json_extract(payload,'$.token')=?",
              new Object[] {System.currentTimeMillis(), token});
      context.sendBroadcast(
          new Intent("dev.pimg.android.REFRESH").setPackage(context.getPackageName()));
    }
  }
}
