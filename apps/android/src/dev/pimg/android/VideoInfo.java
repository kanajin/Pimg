package dev.pimg.android;

import android.content.Context;
import android.media.*;
import android.net.Uri;
import java.io.*;
import org.json.*;

/**
 * Inspect actual tracks and conservative SDR editing limits, not a filename-based capability list.
 */
final class VideoInfo {
  static final int FPS = 30, MAX_PIXELS = 1920 * 1080;

  record Info(
      int width,
      int height,
      int rotation,
      long durationUs,
      double frameRate,
      String mime,
      boolean audio) {
    int displayWidth() {
      return rotation % 180 == 0 ? width : height;
    }

    int displayHeight() {
      return rotation % 180 == 0 ? height : width;
    }

    JSONObject json() throws JSONException {
      return new JSONObject()
          .put("width", width)
          .put("height", height)
          .put("rotation", rotation)
          .put("duration_us", durationUs)
          .put("frame_rate", frameRate)
          .put("mime", mime)
          .put("audio", audio);
    }
  }

  static Info inspect(Context context, Uri uri) throws Exception {
    MediaExtractor extractor = new MediaExtractor();
    try {
      extractor.setDataSource(context, uri, null);
      return inspect(extractor);
    } finally {
      extractor.release();
    }
  }

  static Info inspect(File file) throws Exception {
    AudioEdit.budget(file.length(), AudioEngine.MAX_BYTES);
    MediaExtractor extractor = new MediaExtractor();
    try {
      extractor.setDataSource(file.getPath());
      return inspect(extractor);
    } finally {
      extractor.release();
    }
  }

  static int videoTrack(MediaExtractor extractor) throws IOException {
    int index = -1;
    for (int i = 0; i < extractor.getTrackCount(); i++)
      if (extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).startsWith("video/")) {
        if (index >= 0) throw new IOException("本轮不编辑多视频轨文件");
        index = i;
      }
    if (index < 0) throw new IOException("系统未识别视频轨，播放支持不等于可编辑");
    return index;
  }

  static int audioTrack(MediaExtractor extractor) throws IOException {
    int index = -1;
    for (int i = 0; i < extractor.getTrackCount(); i++)
      if (extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).startsWith("audio/")) {
        if (index >= 0) throw new IOException("本轮不静默丢弃多音轨，请先选单音轨输入");
        index = i;
      }
    return index;
  }

  static Info inspect(MediaExtractor extractor) throws Exception {
    MediaFormat format = extractor.getTrackFormat(videoTrack(extractor));
    int width = format.getInteger(MediaFormat.KEY_WIDTH),
        height = format.getInteger(MediaFormat.KEY_HEIGHT),
        rotation = format.getInteger(MediaFormat.KEY_ROTATION, 0);
    if (width < 2
        || height < 2
        || (long) width * height > 3840L * 2160
        || Math.max(width, height) > 4096) throw new IOException("输入超过本轮4K解码预算或尺寸无效，原件不变");
    if (rotation != 0 && rotation != 90 && rotation != 180 && rotation != 270)
      throw new IOException("视频方向标记不受支持，未忽略方向");
    checkSdr(format);
    checkSquarePixels(format);
    checkGeometry(format, width, height);
    String mime = format.getString(MediaFormat.KEY_MIME);
    if (!format.containsKey(MediaFormat.KEY_DURATION)) throw new IOException("系统没有提供可核验的视频时长");
    long duration = format.getLong(MediaFormat.KEY_DURATION);
    if (duration <= 0) throw new IOException("视频时长无效");
    Number rate = format.getNumber(MediaFormat.KEY_FRAME_RATE);
    double fps = rate == null ? 30 : rate.doubleValue();
    if (!Double.isFinite(fps) || fps < 1 || fps > 120) throw new IOException("输入帧率超出1–120fps编辑范围");
    if (new MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format) == null)
      throw new IOException("此设备没有可用视频解码器");
    return new Info(width, height, rotation, duration, fps, mime, audioTrack(extractor) >= 0);
  }

  static void checkSquarePixels(MediaFormat format) throws IOException {
    int sw = format.getInteger(MediaFormat.KEY_PIXEL_ASPECT_RATIO_WIDTH, 1),
        sh = format.getInteger(MediaFormat.KEY_PIXEL_ASPECT_RATIO_HEIGHT, 1);
    if (sw <= 0 || sh <= 0 || sw != sh) throw new IOException("本轮仅支持方形像素，非1:1像素比例不会静默拉伸后保存");
    if (format.getInteger("horizontal-flip", 0) != 0 || format.getInteger("vertical-flip", 0) != 0)
      throw new IOException("本轮未支持视频镜像标记，原件保持不变");
  }

  static void checkGeometry(MediaFormat format, int expectedWidth, int expectedHeight)
      throws IOException {
    int width = format.getInteger(MediaFormat.KEY_WIDTH),
        height = format.getInteger(MediaFormat.KEY_HEIGHT);
    int left = format.getInteger(MediaFormat.KEY_CROP_LEFT, 0),
        top = format.getInteger(MediaFormat.KEY_CROP_TOP, 0),
        right = format.getInteger(MediaFormat.KEY_CROP_RIGHT, width - 1),
        bottom = format.getInteger(MediaFormat.KEY_CROP_BOTTOM, height - 1);
    if (left < 0
        || top < 0
        || right >= width
        || bottom >= height
        || right - left + 1 != expectedWidth
        || bottom - top + 1 != expectedHeight)
      throw new IOException("视频可见区域/clean aperture与已确认尺寸不一致，未忽略裁切元数据");
  }

  static void checkSdr(MediaFormat format) throws IOException {
    int transfer = format.getInteger(MediaFormat.KEY_COLOR_TRANSFER, 0),
        standard = format.getInteger(MediaFormat.KEY_COLOR_STANDARD, 0),
        color = format.getInteger(MediaFormat.KEY_COLOR_FORMAT, 0);
    if ((transfer != 0 && transfer != MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        || standard == MediaFormat.COLOR_STANDARD_BT2020
        || format.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)
        || format.containsKey(MediaFormat.KEY_HDR10_PLUS_INFO)
        || color == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010
        || format.getInteger("bit-depth", 8) > 8)
      throw new IOException("本轮仅编辑SDR/8位输出；实际HDR/高位深不静默转色");
    String mime = format.getString(MediaFormat.KEY_MIME);
    int profile = format.getInteger(MediaFormat.KEY_PROFILE, -1);
    if ("video/dolby-vision".equals(mime)) throw new IOException("本轮不把杜比视界静默当普通SDR编辑");
    if ("video/av01".equals(mime)
        && profile != -1
        && profile != MediaCodecInfo.CodecProfileLevel.AV1ProfileMain8)
      throw new IOException("本轮不编辑AV1高位深/HDR配置");
    if ("video/x-vnd.on2.vp9".equals(mime)
        && profile != -1
        && profile != MediaCodecInfo.CodecProfileLevel.VP9Profile0
        && profile != MediaCodecInfo.CodecProfileLevel.VP9Profile1)
      throw new IOException("本轮不编辑VP9高位深/HDR配置");
    if ("video/hevc".equals(mime)
        && profile != -1
        && profile != MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
      throw new IOException("本轮不编辑HEVC高位深/HDR配置");
    if ("video/avc".equals(mime)
        && (profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10
            || profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh422
            || profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh444))
      throw new IOException("本轮不编辑高位深/高色度AVC");
  }

  static void crop(Info info, JSONObject clip) throws Exception {
    int x = clip.getInt("x"),
        y = clip.getInt("y"),
        w = clip.getInt("width"),
        h = clip.getInt("height");
    if (x < 0
        || y < 0
        || w < 2
        || h < 2
        || (long) x + w > info.displayWidth()
        || (long) y + h > info.displayHeight()) throw new IOException("裁剪范围超出方向校正后的画面");
    long start = clip.getLong("start"), end = clip.getLong("end");
    if (start < 0 || end - start < 34 || end > info.durationUs() / 1000)
      throw new IOException("视频起止超出实际轨道时长或片段不足34毫秒（一个30fps帧）");
  }

  static MediaFormat encoderFormat(int width, int height, int bitrate) throws Exception {
    if (width < 2
        || height < 2
        || (width & 1) != 0
        || (height & 1) != 0
        || (long) width * height > MAX_PIXELS
        || Math.max(width, height) > 1920
        || Math.min(width, height) > 1080)
      throw new IOException("输出须为偶数尺寸，最多1920×1080或1080×1920；不会静默改变尺寸");
    if (bitrate < 128000 || bitrate > 20000000) throw new IOException("视频码率超出128kbps–20Mbps预算");
    MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
    format.setInteger(
        MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
    format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
    format.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
    format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
    format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
    format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
    format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
    format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
    format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
    MediaCodecList codecs = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
    // Prefer rate control over Android's VBR quality floor when enforcing a user byte target.
    format.setInteger(
        MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
    if (codecs.findEncoderForFormat(format) == null)
      format.setInteger(
          MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
    if (codecs.findEncoderForFormat(format) == null)
      throw new IOException("此设备不支持该H.264输出尺寸/码率，请调低尺寸");
    return format;
  }

  private VideoInfo() {}
}
