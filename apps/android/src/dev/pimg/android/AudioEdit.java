package dev.pimg.android;

import android.content.*;
import android.os.StatFs;
import java.io.*;
import java.util.*;
import org.json.*;

/** Audio preparation uses the same durable physical-copy commit/rollback as image editing. */
class AudioEdit extends ImageCrop {
  AudioEdit(Context c, Store s) {
    super(c, s);
  }

  @Override
  File directory(String id) throws IOException {
    if (!id.matches("[a-f0-9-]{36}")) throw new IOException("音频记录无效");
    File f = new File(context.getFilesDir(), "audio-versions/" + id);
    if (!f.isDirectory() && !f.mkdirs()) throw new IOException("无法创建音频备份目录");
    return f;
  }

  static String overwriteFormat(JSONObject asset) throws Exception {
    String mime = asset.getString("mime"), name = asset.getString("name").toLowerCase(Locale.ROOT);
    if (Set.of("audio/wav", "audio/x-wav", "audio/wave").contains(mime) && name.endsWith(".wav"))
      return "wav";
    if (mime.startsWith("audio/") && name.endsWith(".m4a")) return "m4a";
    if (mime.startsWith("audio/") && name.endsWith(".mp3")) return "mp3";
    if (mime.startsWith("audio/") && name.endsWith(".flac")) return "flac";
    throw new IOException("覆盖支持WAV、M4A、MP3或FLAC；当前格式无安全覆盖路径，可另存，原件不变");
  }

  JSONObject prepare(JSONArray clips, boolean overwrite) throws Exception {
    return prepare(clips, overwrite, "wav");
  }

  JSONObject prepare(JSONArray clips, boolean overwrite, String selectedFormat) throws Exception {
    LOCK.lock();
    String tid = UUID.randomUUID().toString();
    JSONObject p = new JSONObject();
    boolean inserted = false;
    try {
      if (clips.length() < 1 || clips.length() > 16)
        throw new IOException("选择1–16段音频，第一段是覆盖目标/继承来源");
      long duration = 0;
      for (int i = 0; i < clips.length(); i++) {
        JSONObject c = clips.getJSONObject(i);
        if (c.getLong("start") < 0 || c.getLong("end") <= c.getLong("start"))
          throw new IOException("每段结束时间须大于开始时间");
        duration = Math.addExact(duration, c.getLong("end") - c.getLong("start"));
      }
      if (duration > AudioEngine.MAX_MILLIS) throw new IOException("输出超过60分钟预算，未截断");
      String assetId = clips.getJSONObject(0).getString("id");
      store.getWritableDatabase().beginTransaction();
      try {
        if (!store.query("SELECT id FROM tasks WHERE state!='done' LIMIT 1").isEmpty())
          throw new IOException("先完成或安全取消其他整理/传输，再编辑音频");
        for (int i = 0; i < clips.length(); i++) {
          String id = clips.getJSONObject(i).getString("id");
          store.requireActive(id);
          if (!store.asset(id).getString("mime").startsWith("audio/"))
            throw new IOException("只编辑本地音频，不从视频静默抽轨");
        }
        JSONObject asset = store.asset(assetId);
        String mime = asset.getString("mime");
        String format = overwrite ? overwriteFormat(asset) : selectedFormat;
        AudioFileEncoding.available(format);
        p.put("asset_snapshot", asset)
            .put("groups", new JSONArray(store.groups(assetId)))
            .put("overwrite", overwrite)
            .put("clips", new JSONArray(clips.toString()))
            .put("targets", new JSONArray())
            .put("inputs", new JSONArray())
            .put("phase", "preparing")
            .put("format", format)
            .put("new_mime", AudioFileEncoding.mime(format))
            .put("new_name", "音频编辑-" + tid.substring(0, 8) + "." + format)
            .put("duration_ms", duration);
        ContentValues v = new ContentValues();
        v.put("id", tid);
        v.put("type", "audio_edit");
        v.put("asset", assetId);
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
      // Check every distinct current FD length before any full-file hash or private snapshot.
      LinkedHashMap<String, Long> sourceLengths = new LinkedHashMap<>();
      long remainingBudget = AudioEngine.MAX_BYTES;
      for (int i = 0; i < clips.length(); i++) {
        String id = clips.getJSONObject(i).getString("id");
        if (!sourceLengths.containsKey(id)) {
          long length = currentLength(metadata(store.asset(id).getString("uri")));
          budget(length, remainingBudget);
          remainingBudget -= length;
          sourceLengths.put(id, length);
        }
      }
      File dir = directory(tid);
      long pcmBytes = duration * AudioEngine.RATE * AudioEngine.CHANNELS * 2 / 1000 + 44;
      boolean compressed = !p.getString("format").equals("wav");
      long publishedBytes = compressed ? AudioFileEncoding.cap(p.getString("format"), duration) : pcmBytes;
      long outputBytes = compressed ? Math.addExact(pcmBytes, publishedBytes) : pcmBytes;
      media.checkSpace(
          Math.multiplyExact(publishedBytes, Math.max(1, p.getJSONArray("groups").length())));
      space(dir, outputBytes + 128L * 1024 * 1024);
      JSONObject asset = p.getJSONObject("asset_snapshot"),
          first = metadata(asset.getString("uri"));
      String logical = readableHashAt(first, sourceLengths.get(assetId));
      if (!asset.optString("hash").isEmpty() && !logical.equals(asset.getString("hash")))
        throw new IOException("当前目标原件与登记版本不同，请先核对外部修改");
      String raw =
          backup(first, new File(dir, "original"), dir, outputBytes, sourceLengths.get(assetId));
      if (overwrite) targetFormat(first, p.getString("format"), new File(dir, "original"));
      first.put("backup", "original").put("old_hash", raw);
      LinkedHashMap<String, JSONObject> targets = new LinkedHashMap<>();
      targets.put(first.getString("uri"), first);
      p.put("old_hash", logical).put("raw_hash", raw).put("mime", first.getString("mime"));
      for (JSONObject cp : store.query("SELECT * FROM copies WHERE asset=?", assetId)) {
        if (!cp.getString("state").equals("ready")) throw new IOException("目标副本尚未完成");
        JSONObject m = metadata(cp.getString("uri"));
        String visible = readableHashAt(m, sourceLengths.get(assetId));
        if (!visible.equals(logical)
            || (!cp.optString("content_hash").isEmpty()
                && !cp.getString("content_hash").equals(visible)))
          throw new IOException("目标副本已被外部修改，未覆盖");
        if (overwrite) targetFormat(m, p.getString("format"), new File(dir, "original"));
        if (!targets.containsKey(m.getString("uri"))) {
          String actual = hash(m),
              name = actual.equals(raw) ? "original" : "original-" + targets.size();
          if (!name.equals("original")
              && !backup(m, new File(dir, name), dir, outputBytes, currentLength(m)).equals(actual))
            throw new IOException("副本备份时变化");
          m.put("backup", name).put("old_hash", actual);
          targets.put(m.getString("uri"), m);
        }
      }
      for (JSONObject m : targets.values()) {
        List<JSONObject> map =
            store.query("SELECT raw_hash FROM logical_reads WHERE uri=?", m.getString("uri"));
        if (!map.isEmpty()) m.put("logical_raw_hash", map.get(0).getString("raw_hash"));
      }
      p.put("targets", new JSONArray(targets.values()));
      save(tid, p, "paused", "");
      LinkedHashMap<String, File> sources = new LinkedHashMap<>();
      List<File> ordered = new ArrayList<>();
      long totalInput = 0;
      for (int i = 0; i < clips.length(); i++) {
        String id = clips.getJSONObject(i).getString("id");
        File file = sources.get(id);
        if (file == null) {
          JSONObject current = store.asset(id), meta = metadata(current.getString("uri"));
          long currentBytes = currentLength(meta);
          budget(currentBytes, AudioEngine.MAX_BYTES - totalInput);
          if (currentBytes != sourceLengths.get(id)) throw new IOException("音频来源长度在准备时变化，原件不变");
          String h = readableHashAt(meta, currentBytes);
          if (!current.optString("hash").isEmpty() && !current.getString("hash").equals(h))
            throw new IOException("拼接来源已被外部修改，未使用未知版本");
          file =
              id.equals(assetId)
                  ? new File(dir, "original")
                  : new File(dir, "input-" + sources.size());
          if (!id.equals(assetId)) {
            space(dir, currentBytes + outputBytes + 128L * 1024 * 1024);
            try (InputStream in = readable(meta, false);
                FileOutputStream out = new FileOutputStream(file)) {
              copyBounded(in, out, currentBytes, AudioEngine.MAX_BYTES - totalInput);
              out.getFD().sync();
            }
          }
          if (!fileHash(file).equals(h) || !readableHashAt(meta, currentBytes).equals(h))
            throw new IOException("音频输入快照变化，未使用混合版本");
          totalInput = Math.addExact(totalInput, file.length());
          if (totalInput > AudioEngine.MAX_BYTES) throw new IOException("不同来源的输入快照总计超过2GiB预算");
          sources.put(id, file);
          p.getJSONArray("inputs")
              .put(new JSONObject().put("id", id).put("hash", h).put("file", file.getName()));
          save(tid, p, "paused", "");
        }
        ordered.add(file);
      }
      space(dir, outputBytes + 128L * 1024 * 1024);
      File output = new File(dir, "edited");
      File pcm = compressed ? new File(dir, "rendered-pcm") : output;
      AudioEngine.render(ordered, clips, pcm);
      if (compressed) {
        p.put("encoding", AudioFileEncoding.encode(p.getString("format"), pcm, output));
        if (!pcm.delete()) throw new IOException("压缩完成但临时PCM未能清理，保留恢复记录");
      }
      p.put("new_hash", fileHash(output)).put("new_size", output.length()).put("phase", "prepared");
      save(tid, p, "paused", "");
      return store.query("SELECT * FROM tasks WHERE id=?", tid).get(0);
    } catch (Exception e) {
      if (inserted) save(tid, p, "paused", TransferEngine.friendly(e));
      throw e;
    } finally {
      LOCK.unlock();
    }
  }

  void targetFormat(JSONObject meta, String format, File verified) throws Exception {
    if (!overwriteFormat(meta).equals(format)) throw new IOException("副本扩展名与目标格式不一致");
    if (format.equals("mp3") || format.equals("flac")) {
      AudioEngine.Info actual = AudioEngine.inspect(verified);
      if (!AudioFileEncoding.matches(format, verified, actual))
        throw new IOException("原件真实编码与扩展名不一致，不能覆盖");
      try (RandomAccessFile file = new RandomAccessFile(verified, "r")) {
        String magic = AudioEngine.four(file);
        if (format.equals("flac") && !magic.equals("fLaC"))
          throw new IOException("FLAC原件容器不符");
        if (format.equals("mp3")) {
          file.seek(0);
          int first = file.readUnsignedByte(), second = file.readUnsignedByte();
          if (!magic.startsWith("ID3") && !(first == 255 && (second & 224) == 224))
            throw new IOException("MP3原件容器不符");
        }
      }
    }
    if (format.equals("m4a")) {
      try (RandomAccessFile file = new RandomAccessFile(verified, "r")) {
        if (file.length() < 12) throw new IOException("M4A原件容器不完整");
        file.seek(4);
        if (!AudioEngine.four(file).equals("ftyp")) throw new IOException("不是MP4容器，不能仅凭扩展名覆盖");
      }
      AudioEngine.Info actual = AudioEngine.inspect(verified);
      if (actual.wave() || !actual.codec().equals("audio/mp4a-latm"))
        throw new IOException("本轮M4A覆盖只处理AAC音轨，不改变未知原编码");
      // MediaStore can retain MPEG sniffing from an interrupted partial MP4 write.
      // Callers have already matched this URI's full bytes to the verified snapshot.
      meta.put("mime", "audio/mp4");
    }
  }

  @Override
  void unchanged(JSONObject recorded) throws Exception {
    if (!recorded.getString("name").toLowerCase(Locale.ROOT).endsWith(".m4a")
        || !recorded.getString("mime").equals("audio/mp4")) {
      super.unchanged(recorded);
      return;
    }
    JSONObject current = metadata(recorded.getString("uri")),
        structural = new JSONObject(recorded.toString());
    // Only the observed scanner MIME drift is tolerated. Callers separately require the
    // complete old/new SHA, or the exact recorded interrupted-write prefix, before writing.
    if (Set.of("audio/mp4", "audio/x-m4a", "audio/mpeg").contains(current.getString("mime")))
      current.put("mime", "audio/mp4");
    structural.remove("old_hash");
    structural.remove("backup");
    structural.remove("logical_raw_hash");
    if (!current.toString().equals(structural.toString()))
      throw new IOException("音频位置、所有权、卷或未知格式标记已改变；保留备份");
  }

  @Override
  void verifiedPhysical(JSONObject meta, String wanted) throws Exception {
    if (!meta.getString("name").toLowerCase(Locale.ROOT).endsWith(".m4a")) return;
    if (!hash(meta).equals(wanted)) throw new IOException("刷新音频类型前发现外部改写，保留恢复记录");
    ContentValues values = new ContentValues();
    values.put("mime_type", "audio/mp4");
    if (context
            .getContentResolver()
            .update(android.net.Uri.parse(meta.getString("uri")), values, null, null)
        != 1) throw new IOException("系统拒绝刷新M4A类型，文件与恢复记录保留，可重新授权后重试");
    if (!metadata(meta.getString("uri")).getString("mime").equals("audio/mp4")
        || !hash(meta).equals(wanted)) throw new IOException("M4A类型刷新未确认或内容已变化，保留可重试记录");
  }

  void space(File dir, long need) throws IOException {
    if (new StatFs(dir.getPath()).getAvailableBytes() < need)
      throw new IOException("音频快照/输出空间不足，保留128MiB余量；原件不变");
  }

  String backup(JSONObject meta, File to, File dir, long output, long expected) throws Exception {
    long size = currentLength(meta);
    if (size != expected) throw new IOException("备份前音频长度已变化");
    space(dir, size + output + 128L * 1024 * 1024);
    try (InputStream in = input(meta);
        FileOutputStream out = new FileOutputStream(to)) {
      copyBounded(in, out, size, AudioEngine.MAX_BYTES);
      out.getFD().sync();
    }
    String h = fileHash(to);
    try (InputStream verify = new ExactInput(input(meta), size)) {
      if (!Core.hash(verify).sha256().equals(h)) throw new IOException("备份时原音频改变，未请求写入授权");
    }
    return h;
  }

  String readableHashAt(JSONObject meta, long expected) throws Exception {
    if (currentLength(meta) != expected) throw new IOException("音频来源当前长度与快照预算不同，未开始全文件读取");
    try (InputStream in = new ExactInput(readable(meta, false), expected)) {
      return Core.hash(in).sha256();
    }
  }

  static void budget(long length, long remaining) throws IOException {
    if (length < 0 || length > AudioEngine.MAX_BYTES || length > remaining)
      throw new IOException("当前音频长度超过剩余快照预算，未读取或复制原件");
  }

  long currentLength(JSONObject meta) throws Exception {
    try (android.content.res.AssetFileDescriptor fd =
        context
            .getContentResolver()
            .openAssetFileDescriptor(android.net.Uri.parse(meta.getString("uri")), "r")) {
      if (fd == null) throw new IOException("音频原件不可读");
      long size = fd.getLength();
      budget(size, AudioEngine.MAX_BYTES);
      return size;
    }
  }

  @Override
  InputStream input(JSONObject meta) throws IOException {
    try {
      long length = currentLength(meta);
      return new ExactInput(super.input(meta), length);
    } catch (IOException e) {
      throw e;
    } catch (Exception e) {
      throw new IOException("无法核对当前音频长度", e);
    }
  }

  @Override
  InputStream readable(JSONObject meta, boolean raw) throws IOException {
    try {
      if (!store
          .query("SELECT uri FROM logical_reads WHERE uri=?", meta.getString("uri"))
          .isEmpty()) throw new IOException("音频来源带有图片脱敏映射，拒绝使用不一致的逻辑视图");
    } catch (IOException e) {
      throw e;
    } catch (Exception e) {
      throw new IOException("无法核对音频读取记录", e);
    }
    return input(meta);
  }

  @Override
  String fileHash(File file) throws Exception {
    long length = file.length();
    budget(length, AudioEngine.MAX_BYTES);
    try (InputStream in = new ExactInput(new FileInputStream(file), length)) {
      return Core.hash(in).sha256();
    }
  }

  static void copyBounded(InputStream in, OutputStream out, long length, long remaining)
      throws IOException {
    budget(length, remaining);
    transfer(new ExactInput(in, length), out);
  }

  /**
   * Reads exactly the declared size and at most one extra byte to detect growth, never truncates.
   */
  static final class ExactInput extends FilterInputStream {
    long remaining;

    ExactInput(InputStream in, long length) throws IOException {
      super(in);
      budget(length, AudioEngine.MAX_BYTES);
      remaining = length;
    }

    @Override
    public int read() throws IOException {
      byte[] one = new byte[1];
      return read(one, 0, 1) == -1 ? -1 : one[0] & 255;
    }

    @Override
    public int read(byte[] bytes, int offset, int length) throws IOException {
      if (length == 0) return 0;
      if (remaining == 0) {
        if (in.read() != -1) throw new IOException("音频读取中增长，已停止而未静默截断");
        return -1;
      }
      int n = in.read(bytes, offset, (int) Math.min(length, remaining));
      if (n == -1) throw new IOException("音频读取中缩短，原件与恢复记录保留");
      remaining -= n;
      return n;
    }
  }
}
