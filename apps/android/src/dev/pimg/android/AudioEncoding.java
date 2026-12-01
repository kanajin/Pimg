package dev.pimg.android;

import android.media.*;
import android.os.SystemClock;
import java.io.*;
import java.nio.*;
import org.json.*;

/** Platform AAC-LC encoder. Every returned packet is retained; no fake duration truncation. */
final class AudioEncoding {
  static final int BITRATE = 192000;

  static MediaFormat format() {
    MediaFormat f = MediaFormat.createAudioFormat("audio/mp4a-latm", 48000, 2);
    f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
    f.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE);
    f.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
    f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
    return f;
  }

  static String encoder() {
    return new MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format());
  }

  static long cap(long millis) throws IOException {
    if (millis <= 0 || millis > AudioEngine.MAX_MILLIS) throw new IOException("音频输出时长超出预算");
    return millis * 64 + 1024 * 1024;
  }

  static JSONObject encode(File pcm, File output) throws Exception {
    AudioEngine.Info info = AudioEngine.inspect(pcm);
    if (!info.wave() || info.rate() != 48000 || info.channels() != 2)
      throw new IOException("AAC编码需要已核验的48kHz双声道PCM快照");
    String name = encoder();
    if (name == null) throw new IOException("此设备没有可用AAC编码器，可另存WAV，原件不变");
    long maximum = cap(info.durationMs()),
        frames = info.frames(),
        feedFrames = frames + 4096,
        queued = 0,
        encodedBytes = 0,
        packets = 0,
        firstPts = Long.MIN_VALUE,
        lastPts = -1;
    boolean started = false, muxing = false, inputEnd = false, outputEnd = false;
    MediaCodec codec = null;
    MediaMuxer muxer = null;
    int track = -1;
    JSONObject report =
        new JSONObject()
            .put("encoder", name)
            .put("input_frames", frames)
            .put("input_duration_us", frames * 1000000 / 48000)
            .put("bitrate", BITRATE)
            .put("flush_silence_frames", 4096);
    try (RandomAccessFile in = new RandomAccessFile(pcm, "r")) {
      in.seek(info.offset());
      codec = MediaCodec.createByCodecName(name);
      codec.configure(format(), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
      codec.start();
      started = true;
      muxer = new MediaMuxer(output.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
      MediaCodec.BufferInfo buffer = new MediaCodec.BufferInfo();
      byte[] bytes = new byte[16384];
      long progress = SystemClock.elapsedRealtime();
      while (!outputEnd) {
        AudioEngine.interrupted();
        boolean worked = false;
        if (!inputEnd) {
          int slot = codec.dequeueInputBuffer(10000);
          if (slot >= 0) {
            ByteBuffer target = codec.getInputBuffer(slot);
            if (target == null) throw new IOException("AAC编码输入不可用");
            target.clear();
            int count =
                (int) Math.min(Math.min(bytes.length, target.capacity()) / 4, feedFrames - queued);
            long pts = queued * 1000000 / 48000;
            if (count == 0) {
              codec.queueInputBuffer(slot, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
              inputEnd = true;
            } else {
              int fromSource = (int) Math.min(count, Math.max(0, frames - queued));
              java.util.Arrays.fill(bytes, (byte) 0);
              in.readFully(bytes, 0, fromSource * 4);
              target.put(bytes, 0, count * 4);
              codec.queueInputBuffer(slot, 0, count * 4, pts, 0);
              queued += count;
            }
            worked = true;
          }
        }
        int slot = codec.dequeueOutputBuffer(buffer, 10000);
        if (slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
          if (muxing) throw new IOException("AAC编码输出格式发生第二次变化");
          MediaFormat actual = codec.getOutputFormat();
          report.put("format", actual.toString());
          if (!"audio/mp4a-latm".equals(actual.getString(MediaFormat.KEY_MIME))
              || actual.getInteger(MediaFormat.KEY_SAMPLE_RATE) != 48000
              || actual.getInteger(MediaFormat.KEY_CHANNEL_COUNT) != 2)
            throw new IOException("AAC实际格式与确认值不符");
          ByteBuffer csd = actual.getByteBuffer("csd-0");
          if (csd == null || csd.remaining() < 2 || ((csd.get(csd.position()) & 0xf8) >>> 3) != 2)
            throw new IOException("系统编码器没有输出已确认的AAC-LC配置，未提交原件");
          track = muxer.addTrack(actual);
          muxer.start();
          muxing = true;
          worked = true;
        } else if (slot >= 0) {
          try {
            ByteBuffer data = codec.getOutputBuffer(slot);
            if (data == null) throw new IOException("AAC编码输出不可用");
            if ((buffer.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && buffer.size > 0) {
              if (!muxing
                  || buffer.size > 1024 * 1024
                  || buffer.presentationTimeUs < 0
                  || buffer.presentationTimeUs < lastPts) throw new IOException("AAC编码时间戳/输出块无效");
              encodedBytes += buffer.size;
              if (encodedBytes > maximum) throw new IOException("AAC输出超过预算，原件未写入");
              data.position(buffer.offset).limit(buffer.offset + buffer.size);
              muxer.writeSampleData(track, data, buffer);
              if (output.length() > maximum) throw new IOException("M4A文件超过空间预算");
              if (firstPts == Long.MIN_VALUE) firstPts = buffer.presentationTimeUs;
              lastPts = buffer.presentationTimeUs;
              packets++;
            }
            outputEnd = (buffer.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            if (outputEnd) report.put("eos_pts_us", buffer.presentationTimeUs);
            worked = true;
          } finally {
            codec.releaseOutputBuffer(slot, false);
          }
        }
        if (worked) progress = SystemClock.elapsedRealtime();
        else if (SystemClock.elapsedRealtime() - progress > 30000)
          throw new IOException("AAC编码30秒无进展，保留原件和恢复记录");
      }
      if (queued != feedFrames || packets == 0 || !muxing)
        throw new IOException("AAC没有完整接收PCM或没有可用输出");
      muxer.stop();
      muxing = false;
    } finally {
      try {
        if (codec != null) {
          try {
            if (started) codec.stop();
          } finally {
            codec.release();
          }
        }
      } finally {
        if (muxer != null) {
          muxer.release();
        }
      }
    }
    if (output.length() > maximum) throw new IOException("最终M4A超过空间预算，未提交原件");
    try (RandomAccessFile file = new RandomAccessFile(output, "rw")) {
      file.getFD().sync();
    }
    AudioEngine.Info actual = AudioEngine.inspect(output);
    if (actual.wave()
        || actual.rate() != 48000
        || actual.channels() != 2
        || !"audio/mp4a-latm".equals(actual.codec())) throw new IOException("M4A封装回读不符");
    if (actual.durationMs() < info.durationMs() || actual.durationMs() > info.durationMs() + 100)
      throw new IOException("AAC编码时长偏差超过100毫秒，保留原件");
    report
        .put("encoded_packets", packets)
        .put("first_pts_us", firstPts)
        .put("last_pts_us", lastPts)
        .put("output_duration_ms", actual.durationMs())
        .put("output_bytes", output.length());
    return report;
  }
}
