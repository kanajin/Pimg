package dev.pimg.android;

import android.media.*;
import android.os.SystemClock;
import android.view.Surface;
import java.io.*;
import java.nio.*;
import java.util.*;
import org.json.*;

/** SDR frame-timestamp conversion. One decoder/texture at a time, one shared output encoder. */
final class VideoEngine {
  static final long MAX_BYTES = AudioEngine.MAX_BYTES;

  static final class BudgetExceeded extends IOException {
    final JSONObject details;

    BudgetExceeded(String message) {
      this(message, null);
    }

    BudgetExceeded(String message, JSONObject details) {
      super(message);
      this.details = details;
    }
  }

  static final class Encoded implements AutoCloseable {
    final MediaCodec codec;
    final MediaMuxer muxer;
    final Surface input;
    final VideoGl gl;
    final long cap;
    final File output;
    final JSONObject report;
    final MediaCodec.BufferInfo buffer = new MediaCodec.BufferInfo();
    boolean muxing, started, eos;
    int track = -1;
    long frames, packets, lastPts = -1, bytes;

    Encoded(File output, int width, int height, int bitrate, long cap, JSONObject report)
        throws Exception {
      this.output = output;
      this.cap = cap;
      this.report = report;
      MediaFormat format = VideoInfo.encoderFormat(width, height, bitrate);
      String name = new MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format);
      MediaCodec c = null;
      MediaMuxer m = null;
      Surface surface = null;
      VideoGl graphics = null;
      boolean running = false;
      try {
        c = MediaCodec.createByCodecName(name);
        c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        surface = c.createInputSurface();
        graphics = new VideoGl(surface);
        c.start();
        running = true;
        m = new MediaMuxer(output.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        report
            .put("encoder", name)
            .put("requested_format", format.toString())
            .put("configured_input_format", c.getInputFormat().toString())
            .put("width", width)
            .put("height", height)
            .put("fps", VideoInfo.FPS)
            .put("bitrate", bitrate);
      } catch (Exception failure) {
        try {
          if (m != null) m.release();
        } catch (RuntimeException cleanup) {
          failure.addSuppressed(cleanup);
        }
        if (c != null) {
          try {
            if (running) c.stop();
          } catch (RuntimeException cleanup) {
            failure.addSuppressed(cleanup);
          } finally {
            try {
              c.release();
            } catch (RuntimeException cleanup) {
              failure.addSuppressed(cleanup);
            }
          }
        }
        try {
          if (graphics != null) graphics.close();
        } catch (RuntimeException cleanup) {
          failure.addSuppressed(cleanup);
        } finally {
          try {
            if (surface != null) surface.release();
          } catch (RuntimeException cleanup) {
            failure.addSuppressed(cleanup);
          }
        }
        throw failure;
      }
      codec = c;
      muxer = m;
      input = surface;
      gl = graphics;
      started = true;
    }

    void drain(boolean finish) throws Exception {
      long progress = SystemClock.elapsedRealtime();
      while (!eos) {
        AudioEngine.interrupted();
        int slot = codec.dequeueOutputBuffer(buffer, finish ? 10000 : 0);
        if (slot == MediaCodec.INFO_TRY_AGAIN_LATER) {
          if (!finish) return;
          if (SystemClock.elapsedRealtime() - progress > 30000)
            throw new IOException("视频编码30秒无输出，保留原件");
          continue;
        }
        if (slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
          if (muxing) throw new IOException("视频编码输出格式发生第二次变化");
          MediaFormat f = codec.getOutputFormat();
          if (!"video/avc".equals(f.getString(MediaFormat.KEY_MIME))
              || f.getInteger(MediaFormat.KEY_WIDTH) != report.getInt("width")
              || f.getInteger(MediaFormat.KEY_HEIGHT) != report.getInt("height"))
            throw new IOException("实际视频编码尺寸/格式与确认值不同");
          track = muxer.addTrack(f);
          muxer.start();
          muxing = true;
          report.put("format", f.toString());
          progress = SystemClock.elapsedRealtime();
          continue;
        }
        if (slot >= 0) {
          try {
            ByteBuffer data = codec.getOutputBuffer(slot);
            if (data == null) throw new IOException("视频编码缓冲不可用");
            if (buffer.size > 0 && (buffer.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
              if (!muxing
                  || buffer.size > 8 * 1024 * 1024
                  || buffer.presentationTimeUs < 0
                  || buffer.presentationTimeUs <= lastPts) throw new IOException("视频输出时间戳或块大小无效");
              bytes += buffer.size;
              if (bytes > cap) throw new BudgetExceeded("视频编码超过本次空间预算");
              data.position(buffer.offset).limit(buffer.offset + buffer.size);
              muxer.writeSampleData(track, data, buffer);
              lastPts = buffer.presentationTimeUs;
              packets++;
              if (output.length() > cap)
                throw new BudgetExceeded(
                    "视频文件超过空间预算：file="
                        + output.length()
                        + " payload="
                        + bytes
                        + " cap="
                        + cap
                        + " frames="
                        + packets
                        + " bitrate="
                        + report.optInt("bitrate"),
                    report);
            }
            eos = (buffer.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            progress = SystemClock.elapsedRealtime();
          } finally {
            codec.releaseOutputBuffer(slot, false);
          }
        }
      }
    }

    void draw(VideoInfo.Info info, JSONObject clip, int width, int height) throws Exception {
      drain(false);
      gl.draw(info, clip, width, height, frames * 1000000 / VideoInfo.FPS);
      frames++;
      drain(false);
    }

    void finish() throws Exception {
      codec.signalEndOfInputStream();
      drain(true);
      if (!muxing || frames < 1 || packets != frames)
        throw new IOException("编码帧数与已提交画面不同，未延长最后一帧掩盖缺失");
      // The final frame lasts exactly one declared 30fps slot, including one-frame clips.
      MediaCodec.BufferInfo end = new MediaCodec.BufferInfo();
      end.set(0, 0, frames * 1000000 / VideoInfo.FPS, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
      muxer.writeSampleData(track, ByteBuffer.allocate(0), end);
      muxer.stop();
      muxing = false;
      if (output.length() > cap) throw new BudgetExceeded("完成封装后视频超过预算");
      try (RandomAccessFile f = new RandomAccessFile(output, "rw")) {
        f.getFD().sync();
      }
      report
          .put("frames", frames)
          .put("packets", packets)
          .put("last_pts_us", lastPts)
          .put("encoded_bytes", output.length());
    }

    @Override
    public void close() {
      try {
        try {
          if (started) codec.stop();
        } finally {
          codec.release();
        }
      } finally {
        try {
          muxer.release();
        } finally {
          try {
            gl.close();
          } finally {
            input.release();
          }
        }
      }
    }
  }

  static JSONObject render(
      List<File> sources,
      JSONArray clips,
      File output,
      int width,
      int height,
      int bitrate,
      long cap)
      throws Exception {
    if (sources.size() != clips.length() || clips.length() < 1 || clips.length() > 16)
      throw new IOException("选择1–16段视频");
    long duration = 0;
    List<VideoInfo.Info> infos = new ArrayList<>();
    for (int i = 0; i < sources.size(); i++) {
      VideoInfo.Info info = VideoInfo.inspect(sources.get(i));
      VideoInfo.crop(info, clips.getJSONObject(i));
      infos.add(info);
      duration =
          Math.addExact(
              duration,
              clips.getJSONObject(i).getLong("end") - clips.getJSONObject(i).getLong("start"));
    }
    if (duration > AudioEngine.MAX_MILLIS || cap <= 0 || cap > MAX_BYTES)
      throw new IOException("视频输出超出60分钟/2GiB预算");
    JSONObject report =
        new JSONObject().put("requested_duration_ms", duration).put("inputs", new JSONArray());
    try (Encoded target = new Encoded(output, width, height, bitrate, cap, report)) {
      long offset = 0;
      for (int i = 0; i < sources.size(); i++) {
        VideoInfo.Info info = infos.get(i);
        JSONObject clip = clips.getJSONObject(i);
        long length = (clip.getLong("end") - clip.getLong("start")) * 1000;
        report.getJSONArray("inputs").put(info.json());
        segment(sources.get(i), info, clip, target, width, height, offset);
        offset += length;
      }
      long expected = (duration * VideoInfo.FPS + 999) / 1000;
      if (target.frames != expected) throw new IOException("输出帧数与真实时间轴不一致，未提交");
      target.finish();
    }
    VideoInfo.Info actual = VideoInfo.inspect(output);
    if (actual.width() != width
        || actual.height() != height
        || actual.rotation() != 0
        || actual.audio()
        || !actual.mime().equals("video/avc")) throw new IOException("视频封装回读与输出设置不符");
    long expectedDuration = ((duration * VideoInfo.FPS + 999) / 1000) * 1000000 / VideoInfo.FPS;
    if (Math.abs(actual.durationUs() - expectedDuration) > 1000)
      throw new IOException("视频实际时长与输出帧时间轴不符");
    return report;
  }

  static void segment(
      File source,
      VideoInfo.Info info,
      JSONObject clip,
      Encoded target,
      int width,
      int height,
      long offset)
      throws Exception {
    MediaExtractor extractor = new MediaExtractor();
    MediaCodec decoder = null;
    boolean started = false;
    long start = clip.getLong("start") * 1000,
        end = clip.getLong("end") * 1000,
        segmentEnd = offset + end - start,
        lastFrame = -1,
        lastDecoded = -1;
    boolean haveFrame = false, inputEnd = false, outputEnd = false;
    MediaCodec.BufferInfo buffer = new MediaCodec.BufferInfo();
    try {
      extractor.setDataSource(source.getPath());
      int index = VideoInfo.videoTrack(extractor);
      extractor.selectTrack(index);
      MediaFormat format = extractor.getTrackFormat(index);
      format.setInteger(MediaFormat.KEY_ROTATION, 0);
      target.gl.beginSource();
      decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
      decoder.configure(format, target.gl.decoderSurface, null, 0);
      decoder.start();
      started = true;
      if (start > 0) extractor.seekTo(start, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
      long progress = SystemClock.elapsedRealtime();
      while (!outputEnd && target.frames * 1000000 / VideoInfo.FPS < segmentEnd) {
        AudioEngine.interrupted();
        boolean worked = false;
        if (!inputEnd) {
          int slot = decoder.dequeueInputBuffer(10000);
          if (slot >= 0) {
            ByteBuffer data = decoder.getInputBuffer(slot);
            if (data == null) throw new IOException("视频解码输入不可用");
            long size = extractor.getSampleSize();
            if (size > data.capacity() || size > 8 * 1024 * 1024)
              throw new IOException("视频输入压缩帧超过有界缓冲");
            if (size >= 0
                && (extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0)
              throw new IOException("加密视频不在本轮编辑范围");
            int count = extractor.readSampleData(data, 0);
            if (count < 0) {
              decoder.queueInputBuffer(slot, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
              inputEnd = true;
            } else {
              decoder.queueInputBuffer(slot, 0, count, extractor.getSampleTime(), 0);
              extractor.advance();
            }
            worked = true;
          }
        }
        int slot = decoder.dequeueOutputBuffer(buffer, 10000);
        if (slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
          MediaFormat actual = decoder.getOutputFormat();
          VideoInfo.checkSdr(actual);
          VideoInfo.checkSquarePixels(actual);
          VideoInfo.checkGeometry(actual, info.width(), info.height());
          worked = true;
        } else if (slot >= 0) {
          boolean released = false;
          try {
            if (buffer.size > 0) {
              long pts = buffer.presentationTimeUs;
              if (pts < lastDecoded) throw new IOException("视频帧时间戳倒退，未加速/重排未知流");
              if (lastDecoded >= 0 && pts - lastDecoded > 1000000)
                throw new IOException("视频帧时间戳间隙超过1秒，本轮不以长时间定格填补；原件不变");
              if (!haveFrame && pts > start + 1000)
                throw new IOException("起点早于视频轨首个可解码画面，请把起点移到实际视频开始之后；未填补首段");
              lastDecoded = pts;
              // Keep the preceding decoded frame until the next real timestamp is reached.
              while (haveFrame
                  && target.frames * 1000000 / VideoInfo.FPS < segmentEnd
                  && start + target.frames * 1000000 / VideoInfo.FPS - offset < pts)
                target.draw(info, clip, width, height);
              if (pts < end) {
                decoder.releaseOutputBuffer(slot, true);
                released = true;
                target.gl.receive();
                haveFrame = true;
                lastFrame = pts;
              }
            }
            outputEnd = (buffer.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            worked = true;
          } finally {
            if (!released) decoder.releaseOutputBuffer(slot, false);
          }
        }
        if (worked) progress = SystemClock.elapsedRealtime();
        else if (SystemClock.elapsedRealtime() - progress > 30000)
          throw new IOException("视频解码30秒无进展");
        target.drain(false);
      }
      if (!haveFrame) throw new IOException("裁剪范围没有可解码画面");
      if (outputEnd && end - lastFrame > (long) (2000000 / info.frameRate()) + 1000)
        throw new IOException("实际视频画面提前结束，未用长时间定格掩盖缺失");
      while (target.frames * 1000000 / VideoInfo.FPS < segmentEnd)
        target.draw(info, clip, width, height);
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
        extractor.release();
      }
    }
  }

  static void mux(File video, File audio, File output, long cap) throws Exception {
    MediaExtractor v = new MediaExtractor(), a = new MediaExtractor();
    MediaMuxer muxer = null;
    boolean started = false;
    try {
      v.setDataSource(video.getPath());
      int vi = VideoInfo.videoTrack(v);
      v.selectTrack(vi);
      MediaFormat vf = v.getTrackFormat(vi);
      MediaFormat af = null;
      if (audio != null) {
        a.setDataSource(audio.getPath());
        int ai = VideoInfo.audioTrack(a);
        if (ai < 0) throw new IOException("生成的音频轨缺失");
        a.selectTrack(ai);
        af = a.getTrackFormat(ai);
      }
      muxer = new MediaMuxer(output.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
      int vt = muxer.addTrack(vf), at = af == null ? -1 : muxer.addTrack(af);
      muxer.start();
      started = true;
      ByteBuffer data = ByteBuffer.allocateDirect(8 * 1024 * 1024);
      MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
      long[] last = {-1, -1};
      while (v.getSampleTime() >= 0 || (at >= 0 && a.getSampleTime() >= 0)) {
        AudioEngine.interrupted();
        boolean isVideo =
            at < 0
                || a.getSampleTime() < 0
                || (v.getSampleTime() >= 0 && v.getSampleTime() <= a.getSampleTime());
        MediaExtractor from = isVideo ? v : a;
        int n = isVideo ? 0 : 1;
        long size = from.getSampleSize(), pts = from.getSampleTime();
        if (size < 0 || size > data.capacity() || pts < 0 || pts <= last[n])
          throw new IOException("生成轨道的时间戳或封装块无效");
        data.clear();
        int bytes = from.readSampleData(data, 0);
        if (bytes != size) throw new IOException("生成轨道读取长度变化");
        info.set(
            0,
            bytes,
            pts,
            (from.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                ? MediaCodec.BUFFER_FLAG_KEY_FRAME
                : 0);
        muxer.writeSampleData(isVideo ? vt : at, data, info);
        last[n] = pts;
        from.advance();
        if (output.length() > cap) throw new BudgetExceeded("合并音视频超过目标空间预算");
      }
      ByteBuffer empty = ByteBuffer.allocate(0);
      info.set(0, 0, vf.getLong(MediaFormat.KEY_DURATION), MediaCodec.BUFFER_FLAG_END_OF_STREAM);
      muxer.writeSampleData(vt, empty, info);
      if (at >= 0) {
        info.set(0, 0, af.getLong(MediaFormat.KEY_DURATION), MediaCodec.BUFFER_FLAG_END_OF_STREAM);
        muxer.writeSampleData(at, empty, info);
      }
      muxer.stop();
      started = false;
      if (output.length() > cap) throw new BudgetExceeded("最终MP4超过目标字节数，未发布");
      try (RandomAccessFile f = new RandomAccessFile(output, "rw")) {
        f.getFD().sync();
      }
    } finally {
      try {
        v.release();
      } finally {
        try {
          a.release();
        } finally {
          if (muxer != null) muxer.release();
        }
      }
    }
  }

  private VideoEngine() {}
}
