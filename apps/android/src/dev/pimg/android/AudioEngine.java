package dev.pimg.android;

import android.media.*;
import android.os.SystemClock;
import java.io.*;
import java.nio.*;
import java.util.*;
import org.json.*;

/** Bounded PCM decoding and sequential linear resampling; never buffers an entire recording. */
final class AudioEngine {
  static final int RATE = 48000, CHANNELS = 2;
  static final long MAX_MILLIS = 60L * 60 * 1000, MAX_BYTES = 2L * 1024 * 1024 * 1024;

  record Info(
      int rate,
      int channels,
      long durationMs,
      long offset,
      long frames,
      boolean wave,
      String codec) {}

  static void checkFormat(int rate, int channels) throws IOException {
    if (rate < 8000 || rate > 48000 || (channels != 1 && channels != 2))
      throw new IOException("编辑支持8–48kHz单/双声道；此输入超出流式转换范围");
  }

  static int little16(RandomAccessFile in) throws IOException {
    return in.readUnsignedByte() | in.readUnsignedByte() << 8;
  }

  static long little32(RandomAccessFile in) throws IOException {
    return (long) little16(in) | (long) little16(in) << 16;
  }

  static String four(RandomAccessFile in) throws IOException {
    byte[] b = new byte[4];
    in.readFully(b);
    return new String(b, java.nio.charset.StandardCharsets.US_ASCII);
  }

  static long durationMillis(MediaFormat format) throws IOException {
    long micros = format.getLong(MediaFormat.KEY_DURATION);
    if ("audio/mpeg".equals(format.getString(MediaFormat.KEY_MIME))) {
      long delay = format.getInteger(MediaFormat.KEY_ENCODER_DELAY, 0);
      long padding = format.getInteger(MediaFormat.KEY_ENCODER_PADDING, 0);
      if (delay < 0 || delay > 4095 || padding < 0 || padding > 4095)
        throw new IOException("MP3延迟/填充元数据无效");
      micros -= (delay + padding) * 1000000 / format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
    }
    if (micros <= 0) throw new IOException("音频没有有效内容时长");
    return micros / 1000;
  }

  static Info inspect(File file) throws Exception {
    if (file.length() > MAX_BYTES) throw new IOException("单个输入超过2GiB，未编辑");
    try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
      if (file.length() >= 12 && four(in).equals("RIFF")) {
        long end = little32(in) + 8;
        if (!four(in).equals("WAVE") || end != file.length())
          throw new IOException("WAV容器长度不完整或存在未知尾部，未编辑");
        int rate = 0, channels = 0;
        long offset = -1, frames = 0, dataSize = 0;
        boolean fmt = false;
        while (in.getFilePointer() + 8 <= end) {
          String chunk = four(in);
          long size = little32(in), next = Math.addExact(in.getFilePointer(), size + (size & 1));
          if (next > end) throw new IOException("WAV块超出文件边界");
          if (chunk.equals("fmt ")) {
            if (fmt || size < 16) throw new IOException("WAV格式块无效");
            int encoding = little16(in);
            channels = little16(in);
            rate = (int) little32(in);
            long bytesPerSecond = little32(in);
            int block = little16(in), bits = little16(in);
            if (encoding != 1
                || bits != 16
                || block != channels * 2
                || bytesPerSecond != (long) rate * block)
              throw new IOException("WAV编辑仅支持16位线性PCM，不把浮点/高位深静默当16位");
            checkFormat(rate, channels);
            fmt = true;
          } else if (chunk.equals("data")) {
            if (offset >= 0) throw new IOException("不支持多data块WAV");
            offset = in.getFilePointer();
            dataSize = size;
          }
          in.seek(next);
        }
        if (!fmt || offset < 0 || dataSize % (channels * 2) != 0) throw new IOException("WAV数据不完整");
        frames = dataSize / (channels * 2);
        return new Info(rate, channels, frames * 1000 / rate, offset, frames, true, "PCM16 WAV");
      }
    }
    MediaExtractor extractor = new MediaExtractor();
    try {
      extractor.setDataSource(file.getAbsolutePath());
      MediaFormat f = track(extractor);
      int rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE),
          channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
      checkFormat(rate, channels);
      if (!f.containsKey(MediaFormat.KEY_DURATION)) throw new IOException("系统未提供音频时长，暂不能编辑");
      return new Info(
          rate,
          channels,
          durationMillis(f),
          0,
          0,
          false,
          f.getString(MediaFormat.KEY_MIME));
    } finally {
      extractor.release();
    }
  }

  static Info inspect(android.content.Context context, android.net.Uri uri) throws Exception {
    MediaExtractor e = new MediaExtractor();
    try {
      e.setDataSource(context, uri, null);
      MediaFormat f = track(e);
      int rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE),
          channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
      checkFormat(rate, channels);
      if (!f.containsKey(MediaFormat.KEY_DURATION)) throw new IOException("系统未提供音频时长");
      return new Info(
          rate,
          channels,
          durationMillis(f),
          0,
          0,
          false,
          f.getString(MediaFormat.KEY_MIME));
    } finally {
      e.release();
    }
  }

  static MediaFormat track(MediaExtractor e) throws IOException {
    return track(e, false);
  }

  static MediaFormat track(MediaExtractor e, boolean allowVideo) throws IOException {
    int index = -1;
    for (int i = 0; i < e.getTrackCount(); i++) {
      MediaFormat f = e.getTrackFormat(i);
      String mime = f.getString(MediaFormat.KEY_MIME);
      if (!allowVideo && mime != null && mime.startsWith("video/"))
        throw new IOException("音频编辑不从视频静默抽轨");
      if (mime != null && mime.startsWith("audio/")) {
        if (index >= 0) throw new IOException("多音轨输入暂不编辑，请先明确选择音轨");
        index = i;
      }
    }
    if (index < 0) throw new IOException("系统提取器未识别音频轨，播放支持不代表可编辑");
    e.selectTrack(index);
    return e.getTrackFormat(index);
  }

  static void render(List<File> files, JSONArray clips, File output) throws Exception {
    if (files.size() != clips.length() || files.isEmpty() || files.size() > 16)
      throw new IOException("需要1–16段音频");
    long total = 0;
    for (int i = 0; i < clips.length(); i++) {
      JSONObject c = clips.getJSONObject(i);
      long start = c.getLong("start"), end = c.getLong("end");
      if (start < 0 || end <= start) throw new IOException("每段起止时间无效");
      total = Math.addExact(total, end - start);
    }
    if (total > MAX_MILLIS) throw new IOException("本轮输出最多60分钟，未截断");
    long bytes = Math.multiplyExact(total, RATE * CHANNELS * 2 / 1000);
    if (bytes + 44 > MAX_BYTES) throw new IOException("输出超过2GiB，未生成");
    try (FileOutputStream stream = new FileOutputStream(output);
        BufferedOutputStream out = new BufferedOutputStream(stream, 65536)) {
      out.write(header(bytes));
      for (int i = 0; i < files.size(); i++) {
        Info info = inspect(files.get(i));
        JSONObject clip = clips.getJSONObject(i);
        long start = clip.getLong("start"), end = clip.getLong("end");
        if (end > info.durationMs()) throw new IOException("终点超出实际可编辑时长，未补静音");
        Pcm pcm = new Pcm(out, info, start, end);
        if (info.wave()) wave(files.get(i), info, pcm);
        else codec(files.get(i), info, pcm);
        pcm.finish();
      }
      out.flush();
      stream.getFD().sync();
    }
    if (output.length() != bytes + 44) throw new IOException("输出帧数与确认时长不一致，保留原件");
  }

  static byte[] header(long data) {
    ByteBuffer b = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
    b.put(new byte[] {'R', 'I', 'F', 'F'})
        .putInt((int) (data + 36))
        .put(new byte[] {'W', 'A', 'V', 'E', 'f', 'm', 't', ' '})
        .putInt(16)
        .putShort((short) 1)
        .putShort((short) CHANNELS)
        .putInt(RATE)
        .putInt(RATE * CHANNELS * 2)
        .putShort((short) (CHANNELS * 2))
        .putShort((short) 16)
        .put(new byte[] {'d', 'a', 't', 'a'})
        .putInt((int) data);
    return b.array();
  }

  static void wave(File source, Info info, Pcm pcm) throws Exception {
    try (RandomAccessFile in = new RandomAccessFile(source, "r")) {
      in.seek(info.offset() + pcm.startFrame * info.channels() * 2);
      byte[] buffer = new byte[65536];
      long remaining = (pcm.endFrame - pcm.startFrame) * info.channels() * 2,
          index = pcm.startFrame;
      while (remaining > 0) {
        interrupted();
        int n = (int) Math.min(buffer.length, remaining);
        in.readFully(buffer, 0, n);
        pcm.accept(ByteBuffer.wrap(buffer, 0, n).order(ByteOrder.LITTLE_ENDIAN), index);
        index += n / (info.channels() * 2);
        remaining -= n;
      }
    }
  }

  interface DecoderSink {
    long startFrame();

    boolean complete();

    void accept(ByteBuffer bytes, long firstFrame) throws Exception;
  }

  record Decoded(
      boolean eos,
      long firstPacketUs,
      long lastPacketUs,
      int padding,
      long firstFrame,
      long endFrame) {}

  static void codec(File source, Info expected, Pcm pcm) throws Exception {
    decode(source, expected, pcm, false, true);
  }

  static Decoded decode(
      File source, Info expected, DecoderSink pcm, boolean allowVideo, boolean seek)
      throws Exception {
    MediaExtractor e = new MediaExtractor();
    MediaCodec decoder = null;
    boolean started = false;
    try {
      e.setDataSource(source.getAbsolutePath());
      MediaFormat f = track(e, allowVideo);
      boolean mp3 = "audio/mpeg".equals(f.getString(MediaFormat.KEY_MIME));
      int mp3Delay = mp3 ? f.getInteger(MediaFormat.KEY_ENCODER_DELAY, 0) : 0;
      if (mp3) {
        durationMillis(f); // Validate the delay/padding before using them as timeline offsets.
        // Codec2 trims samples but can retain packet timestamps after a whole packet is
        // discarded. Apply declared encoder delay ourselves, keeping continuity checks.
        f.setInteger(MediaFormat.KEY_ENCODER_DELAY, 0);
        f.setInteger(MediaFormat.KEY_ENCODER_PADDING, 0);
      }
      f.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
      decoder = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME));
      decoder.configure(f, null, null, 0);
      decoder.start();
      started = true;
      // Decoder startup and MP3 bit reservoirs need preroll before the exact range.
      // PCM timestamps remain checked; preroll samples are discarded, never replaced by silence.
      long preroll = pcm.startFrame() * 1000000 / expected.rate() - 1000000;
      // Keep the extractor's initial cursor at the original first sample. Seeking to zero
      // can skip negative-time AAC priming packets and lose the first audible frame.
      if (seek && !mp3 && preroll > 0) e.seekTo(preroll, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
      long firstPacket = e.getSampleTime(), lastPacket = Long.MIN_VALUE;
      long firstDecoded = Long.MIN_VALUE, decodedEnd = Long.MIN_VALUE;
      int padding = f.getInteger(MediaFormat.KEY_ENCODER_PADDING, 0);
      boolean inputEnd = false, outputEnd = false;
      MediaCodec.BufferInfo b = new MediaCodec.BufferInfo();
      long progress = SystemClock.elapsedRealtime();
      while (!outputEnd && !pcm.complete()) {
        interrupted();
        boolean worked = false;
        if (!inputEnd) {
          int slot = decoder.dequeueInputBuffer(10000);
          if (slot >= 0) {
            ByteBuffer input = decoder.getInputBuffer(slot);
            if (input == null) throw new IOException("系统解码器输入不可用");
            long size = e.getSampleSize();
            if (size > input.capacity() || size > 1024 * 1024)
              throw new IOException("输入压缩块超过有界解码预算");
            if (size >= 0 && (e.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0)
              throw new IOException("加密音轨不在本轮编辑范围，未尝试按普通音频解码");
            int n = e.readSampleData(input, 0);
            if (n < 0) {
              decoder.queueInputBuffer(slot, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
              inputEnd = true;
            } else {
              lastPacket = e.getSampleTime();
              decoder.queueInputBuffer(slot, 0, n, lastPacket, 0);
              e.advance();
            }
            worked = true;
          }
        }
        int slot = decoder.dequeueOutputBuffer(b, 10000);
        if (slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
          MediaFormat actual = decoder.getOutputFormat();
          if (actual.getInteger(MediaFormat.KEY_SAMPLE_RATE) != expected.rate()
              || actual.getInteger(MediaFormat.KEY_CHANNEL_COUNT) != expected.channels()
              || actual.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                  != AudioFormat.ENCODING_PCM_16BIT)
            throw new IOException("系统解码输出格式与已确认输入不同，未误转换或继续拼接");
          worked = true;
        } else if (slot >= 0) {
          try {
            ByteBuffer output = decoder.getOutputBuffer(slot);
            if (output == null) throw new IOException("系统解码输出不可用");
            output.position(b.offset).limit(b.offset + b.size);
            long first = Math.round(b.presentationTimeUs * (double) expected.rate() / 1000000) - mp3Delay;
            if (b.size > 0) {
              if (firstDecoded == Long.MIN_VALUE) firstDecoded = first;
              decodedEnd = first + b.size / (expected.channels() * 2);
              pcm.accept(output.slice().order(ByteOrder.LITTLE_ENDIAN), first);
            }
            outputEnd = (b.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            worked = true;
          } finally {
            decoder.releaseOutputBuffer(slot, false);
          }
        }
        if (worked) progress = SystemClock.elapsedRealtime();
        else if (SystemClock.elapsedRealtime() - progress > 30000)
          throw new IOException("系统音频解码30秒没有进展，已停止并保留原件");
      }
      return new Decoded(outputEnd, firstPacket, lastPacket, padding, firstDecoded, decodedEnd);
    } finally {
      try {
        if (decoder != null) {
          try {
            if (started) decoder.stop();
          } finally {
            decoder.release();
          }
        }
      } finally {
        e.release();
      }
    }
  }

  static void interrupted() throws InterruptedIOException {
    if (Thread.currentThread().isInterrupted())
      throw new InterruptedIOException("音频处理已停止，原件与恢复记录保留");
  }

  static final class Pcm implements DecoderSink {
    final OutputStream out;
    final Info info;
    final long startFrame, endFrame, desired;
    long accepted, produced;
    int left, right, buffered;
    boolean previous;
    final byte[] buffer = new byte[65536];

    Pcm(OutputStream out, Info info, long start, long end) {
      this(
          out,
          info,
          start * info.rate() / 1000,
          end * info.rate() / 1000,
          (end - start) * RATE / 1000);
    }

    Pcm(OutputStream out, Info info, long startFrame, long endFrame, long desired) {
      this.out = out;
      this.info = info;
      this.startFrame = startFrame;
      this.endFrame = endFrame;
      this.desired = desired;
    }

    public long startFrame() {
      return startFrame;
    }

    public boolean complete() {
      return accepted >= endFrame - startFrame;
    }

    public void accept(ByteBuffer bytes, long index) throws Exception {
      if (bytes.remaining() % (info.channels() * 2) != 0) throw new IOException("系统PCM输出不是完整采样帧");
      while (bytes.remaining() > 0) {
        int l = bytes.getShort(), r = info.channels() == 2 ? bytes.getShort() : l;
        long frame = index++;
        if (frame < startFrame || frame >= endFrame) continue;
        if (frame != startFrame + accepted)
          throw new IOException(
              "解码时间戳不连续（"
                  + info.codec()
                  + "，需要帧"
                  + (startFrame + accepted)
                  + "，收到"
                  + frame
                  + "），未静默补齐或丢弃样本");
        push(l, r);
      }
    }

    void push(int l, int r) throws IOException {
      if (previous) {
        long current = accepted;
        while (produced < desired) {
          long numerator = produced * info.rate(),
              base = numerator / RATE,
              weight = numerator % RATE;
          if (base >= current) break;
          write(
              (int) (left + (l - left) * weight / (long) RATE),
              (int) (right + (r - right) * weight / (long) RATE));
          produced++;
        }
      }
      left = l;
      right = r;
      previous = true;
      accepted++;
    }

    void write(int l, int r) throws IOException {
      if (buffered + 4 > buffer.length) {
        out.write(buffer, 0, buffered);
        buffered = 0;
      }
      buffer[buffered++] = (byte) l;
      buffer[buffered++] = (byte) (l >>> 8);
      buffer[buffered++] = (byte) r;
      buffer[buffered++] = (byte) (r >>> 8);
    }

    void finish() throws Exception {
      if (accepted != endFrame - startFrame || !previous)
        throw new IOException("实际解码样本不足指定范围，未补静音；请缩短终点或使用系统编辑器");
      finishAvailable(desired);
    }

    void finishAvailable(long count) throws Exception {
      if (count < produced || count > desired || (count > 0 && !previous))
        throw new IOException("音频实际可用帧数不能完成时间轴");
      while (produced < count) {
        write(left, right);
        produced++;
      }
      out.write(buffer, 0, buffered);
      buffered = 0;
    }
  }
}
