package dev.pimg.android;

import android.content.*;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import java.io.*;
import java.util.*;
import org.json.*;

/** Video snapshot and rendering journal; durable multi-copy publication remains in ImageCrop. */
class VideoEdit extends ImageCrop {
  VideoEdit(Context context, Store store) {
    super(context, store);
  }

  @Override
  File directory(String id) throws IOException {
    if (!id.matches("[a-f0-9-]{36}")) throw new IOException("视频记录无效");
    File dir = new File(context.getFilesDir(), "video-versions/" + id);
    if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("无法创建视频恢复目录");
    return dir;
  }

  AssetFileDescriptor openDescriptor(Uri uri) throws IOException {
    Bundle options = new Bundle();
    options.putBoolean(MediaStore.EXTRA_ACCEPT_ORIGINAL_MEDIA_FORMAT, true);
    AssetFileDescriptor fd =
        context.getContentResolver().openTypedAssetFileDescriptor(uri, "*/*", options);
    if (fd == null) throw new IOException("视频原始格式不可读取");
    return fd;
  }

  long length(Uri uri) throws IOException {
    try (AssetFileDescriptor fd = openDescriptor(uri)) {
      long size = fd.getLength();
      AudioEdit.budget(size, AudioEngine.MAX_BYTES);
      return size;
    }
  }

  InputStream bounded(Uri uri, long expected) throws IOException {
    AssetFileDescriptor fd = openDescriptor(uri);
    try {
      long size = fd.getLength();
      AudioEdit.budget(size, AudioEngine.MAX_BYTES);
      if (expected >= 0 && size != expected) throw new IOException("视频长度与已确认快照预算不同");
      return new AudioEdit.ExactInput(fd.createInputStream(), size);
    } catch (Exception e) {
      fd.close();
      throw e;
    }
  }

  Uri logicalUri(JSONObject meta) throws IOException {
    try {
      Uri uri = Uri.parse(meta.getString("uri"));
      List<JSONObject> reads =
          store.query("SELECT raw_hash FROM logical_reads WHERE uri=?", uri.toString());
      if (!reads.isEmpty()) {
        try (InputStream raw = bounded(MediaStore.setRequireOriginal(uri), -1)) {
          if (!Core.hash(raw).sha256().equals(reads.get(0).getString("raw_hash")))
            throw new IOException("视频原件已被外部改写，不使用旧脱敏映射");
        }
        uri = MediaStore.getRedactedUri(context.getContentResolver(), uri);
        if (uri == null) throw new IOException("系统不能提供已核验的视频逻辑视图");
      }
      return uri;
    } catch (JSONException | java.security.NoSuchAlgorithmException e) {
      throw new IOException(e);
    }
  }

  @Override
  InputStream input(JSONObject meta) throws IOException {
    return bounded(original(meta), -1);
  }

  @Override
  InputStream readable(JSONObject meta, boolean raw) throws IOException {
    return raw ? input(meta) : bounded(logicalUri(meta), -1);
  }

  @Override
  String fileHash(File file) throws Exception {
    AudioEdit.budget(file.length(), AudioEngine.MAX_BYTES);
    try (InputStream in = new AudioEdit.ExactInput(new FileInputStream(file), file.length())) {
      return Core.hash(in).sha256();
    }
  }

  long available(File dir) {
    return new StatFs(dir.getPath()).getAvailableBytes();
  }

  static long reserve(long measurementCap, long pcm, long audio) {
    return Math.addExact(Math.multiplyExact(measurementCap, 2), Math.addExact(pcm, audio));
  }

  void space(File dir, long need) throws IOException {
    if (available(dir) < Math.addExact(need, 128L * 1024 * 1024))
      throw new IOException("视频快照、编码和所有真实副本空间不足，保留128MiB余量，原件不变");
  }

  String snapshot(
      JSONObject meta, boolean raw, File target, long expected, long remaining, long renderReserve)
      throws Exception {
    AudioEdit.budget(expected, remaining);
    Uri uri = raw ? original(meta) : logicalUri(meta);
    if (length(uri) != expected) throw new IOException("原始/逻辑视频长度与预检不同，未开始复制");
    space(target.getParentFile(), expected + renderReserve);
    try (InputStream in = bounded(uri, expected);
        FileOutputStream out = new FileOutputStream(target)) {
      AudioEdit.copyBounded(in, out, expected, remaining);
      out.getFD().sync();
    }
    String hash = fileHash(target);
    try (InputStream in = bounded(uri, expected)) {
      if (!Core.hash(in).sha256().equals(hash)) throw new IOException("视频来源在快照时变化，未使用混合版本");
    }
    return hash;
  }

  static void requireMp4(JSONObject meta, File snapshot) throws Exception {
    if (!meta.getString("name").toLowerCase(Locale.ROOT).endsWith(".mp4"))
      throw new IOException("原位覆盖仅MP4文件，其他容器请另存MP4");
    try (RandomAccessFile in = new RandomAccessFile(snapshot, "r")) {
      if (in.length() < 12) throw new IOException("MP4容器不完整");
      in.seek(4);
      if (!AudioEngine.four(in).equals("ftyp")) throw new IOException("实际不是已支持的MP4容器，不能仅凭扩展名覆盖");
    }
    VideoInfo.inspect(snapshot);
    meta.put("mime", "video/mp4");
  }

  @Override
  void unchanged(JSONObject recorded) throws Exception {
    JSONObject current = metadata(recorded.getString("uri")),
        structure = new JSONObject(recorded.toString());
    if (recorded.getString("name").toLowerCase(Locale.ROOT).endsWith(".mp4")
        && recorded.getString("mime").equals("video/mp4")
        && Set.of("video/mp4", "video/mpeg", "application/octet-stream")
            .contains(current.getString("mime"))) current.put("mime", "video/mp4");
    structure.remove("old_hash");
    structure.remove("backup");
    structure.remove("logical_raw_hash");
    if (!structure.toString().equals(current.toString()))
      throw new IOException("视频位置、所有权、卷或未知格式标记变化，保留备份");
  }

  @Override
  void verifiedPhysical(JSONObject meta, String wanted) throws Exception {
    if (!hash(meta).equals(wanted)) throw new IOException("更新MP4媒体类型前发现外部变化");
    ContentValues v = new ContentValues();
    v.put("mime_type", "video/mp4");
    if (context.getContentResolver().update(Uri.parse(meta.getString("uri")), v, null, null) != 1
        || !metadata(meta.getString("uri")).getString("mime").equals("video/mp4")
        || !hash(meta).equals(wanted)) throw new IOException("MP4媒体类型/写后内容未确认，可重新授权后恢复；原备份保留");
  }

  void clearTemporary(String tid, boolean canceled) throws IOException {
    File dir = directory(tid);
    File[] files = dir.listFiles();
    if (files == null) throw new IOException("无法核对视频临时文件");
    for (File file : files) {
      String name = file.getName();
      if (name.equals("video-only.mp4")
          || name.equals("audio-pcm")
          || name.equals("audio.m4a")
          || name.matches("input-[0-9]+")
          || (canceled && name.equals("edited")))
        if (!file.delete()) throw new IOException("部分视频临时文件未能清理，旧版备份保留");
    }
  }

  @Override
  void cancel(String tid) throws Exception {
    super.cancel(tid);
    try {
      clearTemporary(tid, true);
    } catch (IOException failure) {
      JSONObject p =
          new JSONObject(
              store.query("SELECT payload FROM tasks WHERE id=?", tid).get(0).getString("payload"));
      save(tid, p, "done", "用户取消视频编辑；" + failure.getMessage());
      throw failure;
    }
  }

  void publicationSpace(long bytes) throws IOException {
    media.checkSpace(bytes);
  }

  @Override
  void run(JSONObject task, boolean rollback) throws Exception {
    LOCK.lock();
    try {
      JSONObject p =
          new JSONObject(
              store
                  .query("SELECT payload FROM tasks WHERE id=?", task.getString("id"))
                  .get(0)
                  .getString("payload"));
      if (p.has("new_hash")) {
        if (!rollback
            && new File(directory(task.getString("id")), "edited").length()
                > p.getLong("output_cap")) throw new IOException("实际视频仍超过已确认体积，未发布；可取消或重新准备");
        long bytes = 0;
        if (p.getBoolean("overwrite")) {
          JSONArray targets = p.getJSONArray("targets");
          for (int i = 0; i < targets.length(); i++)
            bytes =
                Math.addExact(
                    bytes,
                    rollback
                        ? new File(
                                directory(task.getString("id")),
                                targets.getJSONObject(i).getString("backup"))
                            .length()
                        : p.getLong("new_size"));
        } else
          bytes =
              Math.multiplyExact(
                  p.getLong("new_size"), Math.max(1, p.getJSONArray("groups").length()));
        publicationSpace(bytes);
      }
      super.run(task, rollback);
    } finally {
      LOCK.unlock();
    }
  }

  JSONObject prepare(
      JSONArray clips, boolean overwrite, int width, int height, long targetBytes, boolean sound)
      throws Exception {
    LOCK.lock();
    String tid = UUID.randomUUID().toString();
    JSONObject p = new JSONObject();
    boolean inserted = false;
    try {
      if (clips.length() < 1 || clips.length() > 16) throw new IOException("选择1–16段视频，首段是覆盖/继承来源");
      long duration = 0;
      for (int i = 0; i < clips.length(); i++) {
        JSONObject clip = clips.getJSONObject(i);
        long start = clip.getLong("start"), end = clip.getLong("end");
        if (start < 0 || end - start < 34) throw new IOException("每段需至少34毫秒，起止不能倒置");
        duration = Math.addExact(duration, end - start);
      }
      if (duration > AudioEngine.MAX_MILLIS
          || targetBytes < 0
          || targetBytes > AudioEngine.MAX_BYTES) throw new IOException("视频输出超出60分钟/2GiB限制");
      long audioReserve = sound ? AudioEncoding.cap(duration) : 0;
      int bitrate =
          targetBytes == 0
              ? (int)
                  Math.max(256000, Math.min(8000000, (long) width * height * VideoInfo.FPS / 10))
              : (int)
                  Math.min(
                      20000000,
                      Math.max(
                          0,
                          (targetBytes * 92 / 100 - duration * (sound ? 24 : 0) - 65536)
                              * 8000
                              / duration));
      if (targetBytes > 0
          && (bitrate < 128000
              || targetBytes < duration * (sound ? 24 : 0) + 128000L * duration / 8000 + 65536))
        throw new IOException("目标体积不足以容纳最低视频/音频预算，请提高目标或关闭声音");
      VideoInfo.encoderFormat(width, height, bitrate);
      if (sound && AudioEncoding.encoder() == null)
        throw new IOException("设备没有可用AAC编码器，可关闭声音另存，原件不变");
      long outputCap =
          targetBytes == 0
              ? Math.min(
                  AudioEngine.MAX_BYTES,
                  (long) bitrate * duration / 8000 + audioReserve + 4L * 1024 * 1024)
              : targetBytes;
      long measurementCap =
          Math.min(AudioEngine.MAX_BYTES, Math.max(outputCap, outputCap * 12 / 10));
      long pcmReserve = sound ? duration * 192 + 44 : 0,
          renderReserve = reserve(measurementCap, pcmReserve, audioReserve);
      String firstId = clips.getJSONObject(0).getString("id");
      store.getWritableDatabase().beginTransaction();
      try {
        if (!store.query("SELECT id FROM tasks WHERE state!='done' LIMIT 1").isEmpty())
          throw new IOException("先完成或安全取消其他整理/传输，再编辑视频");
        for (int i = 0; i < clips.length(); i++) {
          String id = clips.getJSONObject(i).getString("id");
          store.requireActive(id);
          if (!store.asset(id).getString("mime").startsWith("video/"))
            throw new IOException("所选包含非视频素材");
        }
        JSONObject asset = store.asset(firstId);
        p.put("asset_snapshot", asset)
            .put("groups", new JSONArray(store.groups(firstId)))
            .put("overwrite", overwrite)
            .put("clips", new JSONArray(clips.toString()))
            .put("targets", new JSONArray())
            .put("inputs", new JSONArray())
            .put("phase", "preparing")
            .put("new_mime", "video/mp4")
            .put("new_name", "视频编辑-" + tid.substring(0, 8) + ".mp4")
            .put("width", width)
            .put("height", height)
            .put("sound", sound)
            .put("duration_ms", duration)
            .put("target_bytes", targetBytes)
            .put("output_cap", outputCap)
            .put("bitrate", bitrate);
        ContentValues values = new ContentValues();
        values.put("id", tid);
        values.put("type", "video_edit");
        values.put("asset", firstId);
        values.put("origin", "");
        values.put("payload", p.toString());
        values.put("state", "paused");
        values.put("updated", System.currentTimeMillis());
        store.getWritableDatabase().insertOrThrow("tasks", null, values);
        inserted = true;
        store.getWritableDatabase().setTransactionSuccessful();
      } finally {
        store.getWritableDatabase().endTransaction();
      }
      long publicationReserve =
          Math.multiplyExact(
              outputCap, Math.max(1, p.getJSONArray("groups").length() + (overwrite ? 1 : 0)));
      renderReserve = Math.addExact(renderReserve, publicationReserve);
      LinkedHashMap<String, Long> lengths = new LinkedHashMap<>();
      long remaining = AudioEngine.MAX_BYTES;
      for (int i = 0; i < clips.length(); i++) {
        String id = clips.getJSONObject(i).getString("id");
        if (!lengths.containsKey(id)) {
          JSONObject meta = metadata(store.asset(id).getString("uri"));
          long length = length(id.equals(firstId) && overwrite ? original(meta) : logicalUri(meta));
          AudioEdit.budget(length, remaining);
          remaining -= length;
          lengths.put(id, length);
        }
      }
      File dir = directory(tid);
      space(dir, renderReserve);
      media.checkSpace(outputCap * Math.max(1, p.getJSONArray("groups").length()));
      JSONObject first = metadata(store.asset(firstId).getString("uri"));
      String logical = readableHash(first, false);
      String registered = store.asset(firstId).optString("hash");
      if (!registered.isEmpty() && !registered.equals(logical))
        throw new IOException("目标视频与登记版本不同，保留外部改动");
      String raw =
          snapshot(
              first,
              overwrite,
              new File(dir, "original"),
              lengths.get(firstId),
              AudioEngine.MAX_BYTES,
              renderReserve);
      first.put("old_hash", raw).put("backup", "original");
      LinkedHashMap<String, JSONObject> targets = new LinkedHashMap<>();
      targets.put(first.getString("uri"), first);
      p.put("old_hash", logical)
          .put("raw_hash", raw)
          .put("mime", overwrite ? "video/mp4" : first.getString("mime"));
      if (overwrite) requireMp4(first, new File(dir, "original"));
      for (JSONObject cp : store.query("SELECT * FROM copies WHERE asset=?", firstId)) {
        if (!cp.getString("state").equals("ready")) throw new IOException("目标视频副本未完成");
        JSONObject meta = metadata(cp.getString("uri"));
        String visible = readableHash(meta, false);
        if (!visible.equals(logical)
            || (!cp.optString("content_hash").isEmpty()
                && !cp.getString("content_hash").equals(visible)))
          throw new IOException("视频副本外部内容变化，未覆盖");
        if (!targets.containsKey(meta.getString("uri"))) {
          String actual = readableHash(meta, overwrite),
              backup = actual.equals(raw) ? "original" : "original-" + targets.size();
          if (!backup.equals("original")
              && !snapshot(
                      meta,
                      overwrite,
                      new File(dir, backup),
                      length(overwrite ? original(meta) : logicalUri(meta)),
                      AudioEngine.MAX_BYTES,
                      renderReserve)
                  .equals(actual)) throw new IOException("视频副本快照变化");
          if (overwrite) requireMp4(meta, new File(dir, backup));
          meta.put("old_hash", actual).put("backup", backup);
          targets.put(meta.getString("uri"), meta);
        }
      }
      for (JSONObject meta : targets.values()) {
        List<JSONObject> map =
            store.query("SELECT raw_hash FROM logical_reads WHERE uri=?", meta.getString("uri"));
        if (!map.isEmpty()) meta.put("logical_raw_hash", map.get(0).getString("raw_hash"));
      }
      p.put("targets", new JSONArray(targets.values()));
      save(tid, p, "paused", "");
      LinkedHashMap<String, File> unique = new LinkedHashMap<>();
      List<File> sources = new ArrayList<>();
      long inputUsed = 0;
      for (int i = 0; i < clips.length(); i++) {
        String id = clips.getJSONObject(i).getString("id");
        File source = unique.get(id);
        if (source == null) {
          JSONObject asset = store.asset(id), meta = metadata(asset.getString("uri"));
          long size = length(id.equals(firstId) && overwrite ? original(meta) : logicalUri(meta));
          if (size != lengths.get(id)) throw new IOException("视频来源长度在准备时变化");
          AudioEdit.budget(size, AudioEngine.MAX_BYTES - inputUsed);
          String actual = readableHash(meta, false);
          if (!asset.optString("hash").isEmpty() && !asset.getString("hash").equals(actual))
            throw new IOException("拼接视频输入已被外部改写");
          source =
              id.equals(firstId)
                  ? new File(dir, "original")
                  : new File(dir, "input-" + unique.size());
          if (!id.equals(firstId))
            snapshot(meta, false, source, size, AudioEngine.MAX_BYTES - inputUsed, renderReserve);
          else if (!fileHash(source).equals(raw) || !readableHash(meta, overwrite).equals(raw))
            throw new IOException("首段原件在准备时变化");
          if (!id.equals(firstId) && !fileHash(source).equals(actual))
            throw new IOException("视频输入快照不是已确认版本");
          inputUsed += source.length();
          AudioEdit.budget(inputUsed, AudioEngine.MAX_BYTES);
          unique.put(id, source);
          p.getJSONArray("inputs")
              .put(
                  new JSONObject()
                      .put("id", id)
                      .put("logical_hash", actual)
                      .put("file", source.getName()));
          save(tid, p, "paused", "");
        }
        VideoInfo.crop(VideoInfo.inspect(source), clips.getJSONObject(i));
        sources.add(source);
      }
      File audio = null, pcm = null;
      if (sound) {
        pcm = new File(dir, "audio-pcm");
        space(dir, renderReserve);
        p.put("audio_render", VideoAudio.render(sources, clips, pcm));
        audio = new File(dir, "audio.m4a");
        p.put("audio_encoding", AudioEncoding.encode(pcm, audio));
        if (!pcm.delete()) throw new IOException("视频临时PCM未能清理，保留任务");
      }
      File video = new File(dir, "video-only.mp4"), output = new File(dir, "edited");
      JSONArray passes = new JSONArray();
      p.put("passes", passes);
      for (int attempt = 0; attempt < 2; attempt++) {
        space(dir, Math.addExact(reserve(measurementCap, 0, 0), publicationReserve));
        try {
          JSONObject pass =
              VideoEngine.render(sources, clips, video, width, height, bitrate, measurementCap);
          passes.put(pass);
          VideoEngine.mux(video, audio, output, measurementCap);
          if (output.length() <= outputCap) break;
          if (attempt == 1) throw new IOException("第二次编码仍超过目标体积，请提高目标或降低输出尺寸，未发布");
          bitrate = (int) ((long) bitrate * outputCap * 90 / 100 / output.length());
        } catch (VideoEngine.BudgetExceeded exceeded) {
          passes.put(
              new JSONObject()
                  .put("budget_exceeded", true)
                  .put("bitrate", bitrate)
                  .put("encoder_details", exceeded.details));
          if (attempt == 1)
            throw new IOException("当前编码器无法在所选尺寸与体积内完成视频。请明确调低输出尺寸或增加目标体积后重新准备；原件未变。", exceeded);
          bitrate /= 2;
        }
        VideoInfo.encoderFormat(width, height, bitrate);
        if ((output.exists() && !output.delete()) || (video.exists() && !video.delete()))
          throw new IOException("无法清理第一次临时编码，保留原件");
      }
      VideoInfo.Info result = VideoInfo.inspect(output);
      if (result.width() != width
          || result.height() != height
          || result.audio() != sound
          || result.durationUs() < duration * 1000
          || result.durationUs() > duration * 1000 + 100000)
        throw new IOException("最终视频尺寸/声音/时长与确认范围不符");
      clearTemporary(tid, false);
      p.put("passes", passes)
          .put("new_hash", fileHash(output))
          .put("new_size", output.length())
          .put("phase", "prepared");
      save(tid, p, "paused", "");
      return store.query("SELECT * FROM tasks WHERE id=?", tid).get(0);
    } catch (Exception failure) {
      if (inserted) save(tid, p, "paused", TransferEngine.friendly(failure));
      throw failure;
    } finally {
      LOCK.unlock();
    }
  }
}
