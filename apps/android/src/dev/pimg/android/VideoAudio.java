package dev.pimg.android;

import android.media.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.*;
import org.json.*;

/** Decoded sample timestamps define the audible span; only proven track gaps become silence. */
final class VideoAudio {
  record Track(AudioEngine.Info info, long firstPacketUs) {}

  static Track track(File file) throws Exception {
    MediaExtractor extractor = new MediaExtractor();
    try {
      extractor.setDataSource(file.getPath());
      int index = VideoInfo.audioTrack(extractor);
      if (index < 0) return null;
      extractor.selectTrack(index);
      MediaFormat f = extractor.getTrackFormat(index);
      int rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE),
          channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
      AudioEngine.checkFormat(rate, channels);
      if (!f.containsKey(MediaFormat.KEY_DURATION)) throw new IOException("音轨时长未知，不能保持视频声音时间轴");
      if (extractor.getSampleTime() < 0 && extractor.getSampleSize() < 0)
        throw new IOException("音轨为空，不能当作已验证静音");
      return new Track(
          new AudioEngine.Info(
              rate,
              channels,
              f.getLong(MediaFormat.KEY_DURATION) / 1000,
              0,
              0,
              false,
              f.getString(MediaFormat.KEY_MIME)),
          extractor.getSampleTime());
    } finally {
      extractor.release();
    }
  }

  static void silenceFrames(OutputStream out, long frames) throws IOException {
    long bytes = Math.multiplyExact(frames, 4);
    byte[] zero = new byte[65536];
    while (bytes > 0) {
      AudioEngine.interrupted();
      int count = (int) Math.min(zero.length, bytes);
      out.write(zero, 0, count);
      bytes -= count;
    }
  }

  static final class Timeline implements AudioEngine.DecoderSink {
    final OutputStream out;
    final Track track;
    final long start, end, desired;
    long first = Long.MIN_VALUE, previousEnd = Long.MIN_VALUE, leading;
    AudioEngine.Pcm pcm;

    Timeline(OutputStream out, Track track, long startMs, long endMs) {
      this.out = out;
      this.track = track;
      start = startMs * track.info().rate() / 1000;
      end = endMs * track.info().rate() / 1000;
      desired = (endMs - startMs) * 48;
    }

    public long startFrame() {
      return start;
    }

    public boolean complete() {
      return first != Long.MIN_VALUE && (first >= end || pcm != null && pcm.complete());
    }

    public void accept(ByteBuffer bytes, long frame) throws Exception {
      int block = track.info().channels() * 2;
      if (bytes.remaining() % block != 0) throw new IOException("视频音轨输出不是完整采样帧");
      long until = frame + bytes.remaining() / block;
      if (first == Long.MIN_VALUE) {
        first = frame;
        long packetFrame = Math.round(track.firstPacketUs() * track.info().rate() / 1000000d);
        // Do not turn an unexpected lost decoder prefix into apparent natural silence.
        // Decode starts at the original extractor cursor, including negative AAC priming packets.
        if (first > 0
            && (track.firstPacketUs() <= 0 || first < packetFrame || first - packetFrame > 4096))
          throw new IOException("解码音轨起点与原始起始包不一致，未用静音掩盖丢失样本");
        leading =
            Math.min(
                desired, Math.max(0, Math.round((first - start) * 48000d / track.info().rate())));
        silenceFrames(out, leading);
        if (first < end)
          pcm =
              new AudioEngine.Pcm(
                  out, track.info(), Math.max(start, first), end, desired - leading);
      }
      if (previousEnd != Long.MIN_VALUE && frame != previousEnd)
        throw new IOException("音轨中间有时间戳间隙或重叠，未静默改变声画位置");
      previousEnd = until;
      if (pcm != null) pcm.accept(bytes, frame);
    }

    JSONObject finish(AudioEngine.Decoded result) throws Exception {
      if (first == Long.MIN_VALUE) throw new IOException("音轨没有可验证的解码样本");
      long audible = 0;
      if (pcm != null) {
        if (pcm.complete()) {
          pcm.finish();
          audible = pcm.desired;
        } else {
          // A natural trailing gap is accepted only after EOS and verification of the final
          // AAC frame. A missing decoded packet must not be hidden by end padding.
          if (!result.eos()
              || !track.info().codec().equals("audio/mp4a-latm")
              || result.lastPacketUs() == Long.MIN_VALUE)
            throw new IOException("无法验证音轨尾端，未填静音掩盖样本不足");
          long expectedEnd =
              Math.round(result.lastPacketUs() * track.info().rate() / 1000000d)
                  + 1024
                  - result.padding();
          if (Math.abs(result.endFrame() - expectedEnd) > 1)
            throw new IOException("AAC尾端解码样本与最后编码帧不符，未发布视频");
          audible = Math.min(pcm.desired, Math.round(pcm.accepted * 48000d / track.info().rate()));
          pcm.finishAvailable(audible);
        }
      }
      long trailing = desired - leading - audible;
      silenceFrames(out, trailing);
      return new JSONObject()
          .put("first_packet_us", track.firstPacketUs())
          .put("first_decoded_frame", first)
          .put("decoded_rate", track.info().rate())
          .put("leading_silence_frames", leading)
          .put("trailing_silence_frames", trailing)
          .put("audible_frames", audible)
          .put("decoded_eos", result.eos());
    }
  }

  static JSONObject render(List<File> files, JSONArray clips, File output) throws Exception {
    long duration = 0;
    for (int i = 0; i < clips.length(); i++)
      duration += clips.getJSONObject(i).getLong("end") - clips.getJSONObject(i).getLong("start");
    if (duration <= 0 || duration > AudioEngine.MAX_MILLIS) throw new IOException("视频声音时长超出预算");
    JSONArray spans = new JSONArray();
    try (FileOutputStream stream = new FileOutputStream(output);
        BufferedOutputStream out = new BufferedOutputStream(stream, 65536)) {
      out.write(AudioEngine.header(duration * 192));
      for (int i = 0; i < files.size(); i++) {
        long start = clips.getJSONObject(i).getLong("start"),
            end = clips.getJSONObject(i).getLong("end");
        Track track = track(files.get(i));
        if (track == null) {
          silenceFrames(out, (end - start) * 48);
          spans.put(new JSONObject().put("clip", i).put("no_audio", true));
          continue;
        }
        Timeline timeline = new Timeline(out, track, start, end);
        // Start at the real first compressed packet, never seek away priming. Stream and discard
        // preroll; no whole-track PCM buffer is retained.
        AudioEngine.Decoded decoded =
            AudioEngine.decode(files.get(i), track.info(), timeline, true, false);
        spans.put(timeline.finish(decoded).put("clip", i));
      }
      out.flush();
      stream.getFD().sync();
    }
    if (output.length() != duration * 192 + 44) throw new IOException("视频声音样本长度与时间轴不一致");
    return new JSONObject().put("duration_ms", duration).put("spans", spans);
  }

  private VideoAudio() {}
}
