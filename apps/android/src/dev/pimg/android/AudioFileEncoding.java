package dev.pimg.android;

import java.io.*;
import org.json.JSONObject;

final class AudioFileEncoding {
  static String mime(String format) throws IOException {
    return switch (format) {
      case "wav" -> "audio/wav";
      case "m4a" -> "audio/mp4";
      case "mp3" -> "audio/mpeg";
      case "flac" -> "audio/flac";
      default -> throw new IOException("请选择WAV、M4A、MP3或FLAC输出");
    };
  }

  static boolean matches(String format, File file, AudioEngine.Info actual) throws IOException {
    if (format.equals("flac")) {
      // Android's FLAC extractor may decode internally and expose audio/raw.
      // Require the native FLAC container as well; raw MIME alone proves nothing.
      try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
        return AudioEngine.four(input).equals("fLaC")
            && (actual.codec().equals("audio/flac") || actual.codec().equals("audio/raw"));
      }
    }
    return actual.codec().equals(mime(format));
  }

  static void available(String format) throws IOException {
    mime(format);
    if (format.equals("m4a") && AudioEncoding.encoder() == null)
      throw new IOException("此设备没有AAC编码器，可另存WAV");
    if (format.equals("flac") && FlacEncoding.encoder() == null)
      throw new IOException("此设备没有FLAC编码器，可另存WAV");
  }

  static long cap(String format, long millis) throws IOException {
    long compressed = AudioEncoding.cap(millis);
    return format.equals("flac") ? millis * 200 + 1024 * 1024 : compressed;
  }

  static JSONObject encode(String format, File pcm, File output) throws Exception {
    if (format.equals("m4a")) return AudioEncoding.encode(pcm, output);
    available(format);
    AudioEngine.Info info = AudioEngine.inspect(pcm);
    if (!info.wave() || info.rate() != 48000 || info.channels() != 2)
      throw new IOException("音频编码需要48kHz双声道PCM16快照");
    if (format.equals("mp3")) Mp3Encoding.encode(pcm, output, info);
    else if (format.equals("flac")) FlacEncoding.encode(pcm, output, info);
    else throw new IOException("未知压缩格式");
    AudioEngine.Info actual = AudioEngine.inspect(output);
    if (!matches(format, output, actual) || actual.rate() != 48000 || actual.channels() != 2
        || Math.abs(actual.durationMs() - info.durationMs()) > (format.equals("mp3") ? 100 : 1)
        || output.length() > cap(format, info.durationMs()))
      throw new IOException("编码输出格式/时长校验失败，原件不变：" + actual + "，预期 " + format + " / " + info.durationMs() + "ms");
    return new JSONObject().put("format", format).put("input_frames", info.frames())
        .put("output_duration_ms", actual.durationMs()).put("output_bytes", output.length());
  }
}
