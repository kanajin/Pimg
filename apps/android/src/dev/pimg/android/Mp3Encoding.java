package dev.pimg.android;

import de.sciss.jump3r.mp3.*;
import de.sciss.jump3r.mpg.*;
import java.io.*;

/** Fixed-size PCM blocks; the Java encoder needs no native library or whole-file buffer. */
final class Mp3Encoding {
  static void encode(File pcm, File output, AudioEngine.Info info) throws Exception {
    Lame lame = new Lame();
    GainAnalysis gain = new GainAnalysis();
    BitStream bits = new BitStream();
    Presets presets = new Presets();
    QuantizePVT privateQuantize = new QuantizePVT();
    Quantize quantize = new Quantize();
    VBRTag tag = new VBRTag();
    Version version = new Version();
    ID3Tag id3 = new ID3Tag();
    Reservoir reservoir = new Reservoir();
    Takehiro takehiro = new Takehiro();
    MPGLib decoder = new MPGLib();
    Interface decoderInterface = new Interface();
    Common common = new Common();
    lame.setModules(gain, bits, presets, privateQuantize, quantize, tag, version, id3, decoder);
    bits.setModules(gain, decoder, version, tag);
    id3.setModules(bits, version);
    presets.setModules(lame);
    quantize.setModules(bits, reservoir, privateQuantize, takehiro);
    privateQuantize.setModules(takehiro, reservoir, lame.enc.psy);
    reservoir.setModules(bits);
    takehiro.setModules(privateQuantize);
    tag.setModules(lame, bits, version);
    decoder.setModules(decoderInterface, common);
    decoderInterface.setModules(tag, common);
    LameGlobalFlags flags = lame.lame_init();
    try (RandomAccessFile in = new RandomAccessFile(pcm, "r");
        RandomAccessFile out = new RandomAccessFile(output, "rw")) {
      flags.num_channels = 2;
      flags.in_samplerate = flags.out_samplerate = 48000;
      flags.num_samples = Math.toIntExact(info.frames());
      flags.brate = 192;
      flags.quality = 5;
      flags.mode = MPEGMode.JOINT_STEREO;
      flags.VBR = VbrMode.vbr_off;
      flags.bWriteVbrTag = true;
      flags.write_id3tag_automatic = false;
      if (lame.lame_init_params(flags) < 0) throw new IOException("MP3编码器初始化失败");
      in.seek(info.offset());
      out.setLength(0);
      int[] left = new int[4096], right = new int[4096];
      byte[] pcmBytes = new byte[16384], encoded = new byte[16384];
      long remaining = info.frames(), cap = AudioEncoding.cap(info.durationMs());
      while (remaining > 0) {
        AudioEngine.interrupted();
        int count = (int) Math.min(4096, remaining);
        in.readFully(pcmBytes, 0, count * 4);
        for (int i = 0; i < count; i++) {
          int at = i * 4;
          left[i] = ((pcmBytes[at] & 255) | (pcmBytes[at + 1] << 8)) << 16;
          right[i] = ((pcmBytes[at + 2] & 255) | (pcmBytes[at + 3] << 8)) << 16;
        }
        int size = lame.lame_encode_buffer_int(flags, left, right, count, encoded, 0, encoded.length);
        write(out, encoded, size, cap);
        remaining -= count;
      }
      AudioEngine.interrupted();
      write(out, encoded, lame.lame_encode_flush(flags, encoded, 0, encoded.length), cap);
      int tagSize = tag.getLameTagFrame(flags, encoded);
      if (tagSize <= 0 || tagSize > encoded.length || tagSize > out.length())
        throw new IOException("MP3时长/延迟标记生成失败");
      out.seek(0);
      out.write(encoded, 0, tagSize);
      out.getFD().sync();
    } finally {
      lame.lame_close(flags);
    }
  }

  private static void write(RandomAccessFile out, byte[] bytes, int count, long cap) throws IOException {
    if (count < 0 || count > bytes.length || out.getFilePointer() + count > cap)
      throw new IOException("MP3编码失败或输出超过空间预算");
    out.write(bytes, 0, count);
  }
}
