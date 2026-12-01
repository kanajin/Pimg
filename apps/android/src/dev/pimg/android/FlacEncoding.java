package dev.pimg.android;

import android.media.*;
import android.os.SystemClock;
import java.io.*;
import java.nio.ByteBuffer;

/** Android FLAC packets already contain native FLAC frames (not an MP4 container). */
final class FlacEncoding {
  static MediaFormat format() {
    MediaFormat f = MediaFormat.createAudioFormat("audio/flac", 48000, 2);
    f.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
    f.setInteger(MediaFormat.KEY_FLAC_COMPRESSION_LEVEL, 5);
    f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
    return f;
  }

  static String encoder() {
    return new MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format());
  }

  static void encode(File pcm, File output, AudioEngine.Info info) throws Exception {
    String name = encoder();
    if (name == null) throw new IOException("此设备没有FLAC编码器，可另存WAV，原件不变");
    MediaCodec codec = MediaCodec.createByCodecName(name);
    boolean started = false, inputEnd = false, outputEnd = false, header = false;
    long queued = 0, packets = 0, progress = SystemClock.elapsedRealtime();
    long maximum = AudioFileEncoding.cap("flac", info.durationMs());
    try (RandomAccessFile in = new RandomAccessFile(pcm, "r");
        RandomAccessFile out = new RandomAccessFile(output, "rw")) {
      out.setLength(0);
      in.seek(info.offset());
      codec.configure(format(), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
      codec.start();
      started = true;
      MediaCodec.BufferInfo buffer = new MediaCodec.BufferInfo();
      byte[] bytes = new byte[16384];
      while (!outputEnd) {
        AudioEngine.interrupted();
        boolean worked = false;
        if (!inputEnd) {
          int slot = codec.dequeueInputBuffer(10000);
          if (slot >= 0) {
            ByteBuffer target = codec.getInputBuffer(slot);
            if (target == null || target.capacity() < 4) throw new IOException("FLAC输入缓冲无效");
            target.clear();
            int count = (int) Math.min(Math.min(bytes.length, target.capacity()) / 4, info.frames() - queued);
            in.readFully(bytes, 0, count * 4);
            target.put(bytes, 0, count * 4);
            inputEnd = count == 0;
            codec.queueInputBuffer(slot, 0, count * 4, queued * 1000000 / 48000,
                inputEnd ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
            queued += count;
            worked = true;
          }
        }
        int slot = codec.dequeueOutputBuffer(buffer, 10000);
        if (slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
          worked = true;
        } else if (slot >= 0) {
          try {
            ByteBuffer data = codec.getOutputBuffer(slot);
            if (data == null || buffer.size < 0 || buffer.size > 1024 * 1024)
              throw new IOException("FLAC输出缓冲无效");
            if (buffer.size > 0) {
              if (out.length() + buffer.size > maximum) throw new IOException("FLAC输出超过空间预算");
              data.position(buffer.offset).limit(buffer.offset + buffer.size);
              if ((buffer.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                if (header || buffer.size < 42 || buffer.size > 65536)
                  throw new IOException("不支持的FLAC元数据长度: " + buffer.size);
                byte[] config = new byte[buffer.size];
                data.get(config);
                if (config[0] != 'f' || config[1] != 'L' || config[2] != 'a' || config[3] != 'C'
                    || (config[4] & 127) != 0 || config[5] != 0 || config[6] != 0 || config[7] != 34)
                  throw new IOException("FLAC头部校验失败");
                // The platform can append a Vorbis comment after STREAMINFO.
                int at = 4;
                boolean last = false;
                while (!last && at + 4 <= config.length) {
                  last = (config[at] & 128) != 0;
                  int type = config[at] & 127;
                  int length = ((config[at + 1] & 255) << 16)
                      | ((config[at + 2] & 255) << 8) | (config[at + 3] & 255);
                  if (type == 127 || (at != 4 && type == 0) || length > config.length - at - 4)
                    throw new IOException("FLAC元数据块不完整");
                  at += 4 + length;
                }
                if (!last || at != config.length) throw new IOException("FLAC元数据末尾无效");
                out.write(config);
                header = true;
              } else {
                if (!header) throw new IOException("FLAC输出缺少STREAMINFO");
                while (data.hasRemaining()) {
                  int count = Math.min(bytes.length, data.remaining());
                  data.get(bytes, 0, count);
                  out.write(bytes, 0, count);
                }
                packets++;
              }
            }
            outputEnd = (buffer.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            worked = true;
          } finally {
            codec.releaseOutputBuffer(slot, false);
          }
        }
        if (worked) progress = SystemClock.elapsedRealtime();
        else if (SystemClock.elapsedRealtime() - progress > 30000) throw new IOException("FLAC编码30秒无进展");
      }
      if (!header || packets == 0 || queued != info.frames()) throw new IOException("FLAC输出不完整");
      // Streaming encoders cannot seek back: finalize total samples and PCM MD5 ourselves.
      out.seek(18);
      long stream = out.readLong();
      if ((stream >>> 44) != 48000 || ((stream >>> 41) & 7) != 1 || ((stream >>> 36) & 31) != 15)
        throw new IOException("FLAC实际采样格式不符");
      out.seek(18);
      out.writeLong((stream & ~0xfffffffffL) | info.frames());
      java.security.MessageDigest md5 = java.security.MessageDigest.getInstance("MD5");
      in.seek(info.offset());
      long remaining = info.frames() * 4;
      while (remaining > 0) {
        AudioEngine.interrupted();
        int count = (int) Math.min(bytes.length, remaining);
        in.readFully(bytes, 0, count);
        md5.update(bytes, 0, count);
        remaining -= count;
      }
      out.write(md5.digest());
      out.getFD().sync();
    } finally {
      try { if (started) codec.stop(); } finally { codec.release(); }
    }
  }
}
