package dev.pimg.android;

import android.content.Context;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.*;
import javax.net.ssl.*;
import org.json.*;

final class Api {
  final Context context;
  final String origin;
  final Secrets secrets;

  interface Guard {
    void check() throws Exception;
  }

  private final Guard guard;
  private final android.net.Network network;

  static final class Failure extends IOException {
    final int code;

    Failure(int code, String message) {
      super(message);
      this.code = code;
    }
  }

  Api(Context context, String origin) {
    this(context, origin, () -> {});
  }

  Api(Context context, String origin, Guard guard) {
    this(context, origin, guard, null);
  }

  Api(Context context, String origin, Guard guard, android.net.Network network) {
    this.network = network;
    this.guard = guard;
    this.context = context;
    this.origin = Core.origin(origin);
    secrets = new Secrets(context);
  }

  HttpsURLConnection connection(String path, String method) throws Exception {
    guard.check();
    if (!path.startsWith("/api/")) throw new IOException("接口路径无效");
    URL url = new URL(origin + path);
    HttpsURLConnection c =
        (HttpsURLConnection) (network == null ? url.openConnection() : network.openConnection(url));
    c.setInstanceFollowRedirects(false);
    c.setConnectTimeout(20000);
    c.setReadTimeout(45000);
    c.setRequestMethod(method);
    c.setRequestProperty("x-pimg-request", "1");
    c.setRequestProperty("Accept", "application/json");
    String cookie = secrets.read(origin);
    if (!cookie.isEmpty()) c.setRequestProperty("Cookie", cookie);
    String pem = context.getSharedPreferences("settings", 0).getString("ca:" + origin, "");
    if (!pem.isEmpty()) {
      X509Certificate cert =
          (X509Certificate)
              CertificateFactory.getInstance("X.509")
                  .generateCertificate(
                      new ByteArrayInputStream(
                          android.util.Base64.decode(pem, android.util.Base64.DEFAULT)));
      cert.checkValidity();
      KeyStore keys = KeyStore.getInstance(KeyStore.getDefaultType());
      keys.load(null);
      keys.setCertificateEntry("pimg-user-ca", cert);
      TrustManagerFactory tm =
          TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      tm.init(keys);
      SSLContext ssl = SSLContext.getInstance("TLS");
      ssl.init(null, tm.getTrustManagers(), null);
      c.setSSLSocketFactory(ssl.getSocketFactory());
    }
    // Keep the platform hostname verifier. Custom CA trust is scoped to this exact origin.
    return c;
  }

  JSONObject json(String method, String path, JSONObject body) throws Exception {
    return bytes(
        method,
        path,
        body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8),
        "application/json");
  }

  JSONObject bytes(String method, String path, byte[] body, String type) throws Exception {
    HttpsURLConnection c = connection(path, method);
    try {
      if (body != null) {
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", type);
        c.setFixedLengthStreamingMode(body.length);
        try (OutputStream out = c.getOutputStream()) {
          out.write(body);
        }
      }
      int status = c.getResponseCode();
      if (status < 200 || status >= 300) throw failure(status);
      String set = c.getHeaderField("Set-Cookie");
      if (set != null && path.equals("/api/auth/session")) {
        String cookie = set.split(";", 2)[0];
        if (!cookie.startsWith("__Host-pimg-session=")) throw new IOException("服务器返回非预期会话");
        secrets.save(origin, cookie);
      }
      try (InputStream in = c.getInputStream()) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) != -1) {
          if (out.size() + n > 4 * 1024 * 1024) throw new IOException("服务响应超过限制");
          out.write(buffer, 0, n);
        }
        return out.size() == 0
            ? new JSONObject()
            : new JSONObject(out.toString(StandardCharsets.UTF_8));
      }
    } finally {
      c.disconnect();
    }
  }

  static Failure failure(int status) {
    return new Failure(
        status,
        switch (status) {
          case 401 -> "登录已失效，请重新登录后重试队列";
          case 403 -> "服务器拒绝访问，请检查地址与权限";
          case 409 -> "远端已变化或上传参数冲突，请刷新后重试";
          case 410 -> "远端上传已过期，请重试以新建任务";
          case 429 -> "服务器正忙，请稍后重试";
          default -> "服务器请求失败（HTTP " + status + "）";
        });
  }

  void index(Store store) throws Exception {
    // Offsets are not snapshot-consistent when other clients import; final server SHA dedup remains
    // authoritative.
    store.getWritableDatabase().execSQL("DELETE FROM remote WHERE origin=?", new Object[] {origin});
    int offset = 0;
    while (true) {
      JSONObject page = json("GET", "/api/assets?limit=120&offset=" + offset, null);
      JSONArray items = page.getJSONArray("items");
      store.getWritableDatabase().beginTransaction();
      try {
        for (int i = 0; i < items.length(); i++) {
          JSONObject a = items.getJSONObject(i);
          store
              .getWritableDatabase()
              .execSQL(
                  "INSERT OR REPLACE INTO remote VALUES (?,?,?,?)",
                  new Object[] {origin, a.getString("id"), a.getString("sha256"), a.toString()});
        }
        store.getWritableDatabase().setTransactionSuccessful();
      } finally {
        store.getWritableDatabase().endTransaction();
      }
      offset += items.length();
      if (items.length() == 0 || offset >= page.getInt("total")) break;
      if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
    }
  }

  String ensureGroup(String name) throws Exception {
    JSONArray groups = json("GET", "/api/library", null).getJSONArray("groups");
    for (int i = 0; i < groups.length(); i++)
      if (Core.groupKey(groups.getJSONObject(i).getString("name")).equals(Core.groupKey(name)))
        return groups.getJSONObject(i).getString("id");
    try {
      return json("POST", "/api/groups", new JSONObject().put("name", name)).getString("id");
    } catch (Failure failure) {
      if (failure.code != 409) throw failure;
      groups = json("GET", "/api/library", null).getJSONArray("groups");
      for (int i = 0; i < groups.length(); i++)
        if (Core.groupKey(groups.getJSONObject(i).getString("name")).equals(Core.groupKey(name)))
          return groups.getJSONObject(i).getString("id");
      throw failure;
    }
  }

  void merge(
      String remoteId,
      String expectedHash,
      java.util.List<String> groups,
      java.util.List<String> tags)
      throws Exception {
    java.util.List<String> desired = new java.util.ArrayList<>();
    for (String group : groups) desired.add(ensureGroup(group));
    for (int attempt = 0; attempt < 3; attempt++) {
      JSONObject latest = json("GET", "/api/assets/" + remoteId, null);
      if (!latest.getString("sha256").equals(expectedHash))
        throw new IOException("远端内容已被其他设备更新，已停止归类；本地与远端文件均保留，请重试比较版本");
      java.util.List<String> oldGroups = Store.strings(latest.getJSONArray("group_ids"));
      java.util.List<String> oldTags = Store.strings(latest.getJSONArray("tags"));
      java.util.List<String> mergedGroups = Core.union(oldGroups, desired),
          mergedTags = Core.union(oldTags, tags);
      if (mergedGroups.size() > 32) throw new IOException("合并后超过32个分组；远端原归属已保留");
      if (mergedTags.size() > 50) throw new IOException("合并后超过50个标签；远端原标签已保留");
      if (mergedGroups.equals(oldGroups) && mergedTags.equals(oldTags)) return;
      try {
        json(
            "PATCH",
            "/api/assets/" + remoteId,
            new JSONObject()
                .put("version", latest.getLong("version"))
                .put("group_ids", new JSONArray(mergedGroups))
                .put("tags", new JSONArray(mergedTags)));
        return;
      } catch (Failure e) {
        if (e.code != 409 || attempt == 2) throw e;
      }
    }
  }
}
