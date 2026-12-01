package dev.pimg.android;

import java.io.*;
import java.net.URI;
import java.security.*;
import java.text.Normalizer;
import java.util.*;

/** Android-independent transfer invariants, exercised by build.sh. */
public final class Core {
  public static final int CHUNK = 4 * 1024 * 1024;
  public static final long MAX_UPLOAD = 2L * 1024 * 1024 * 1024;

  private Core() {}

  public static String origin(String input) {
    URI u = URI.create(input.trim());
    if (!"https".equals(u.getScheme())
        || u.getHost() == null
        || u.getUserInfo() != null
        || u.getQuery() != null
        || u.getFragment() != null
        || (!u.getPath().isEmpty() && !u.getPath().equals("/")))
      throw new IllegalArgumentException("请输入 HTTPS 主机地址，不含账号、路径或查询参数");
    return "https://" + u.getRawAuthority();
  }

  public static String groupName(String input) {
    String s = Normalizer.normalize(input.trim(), Normalizer.Form.NFC);
    if (s.isEmpty()
        || s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 180
        || s.equals(".")
        || s.equals("..")
        || s.endsWith(".")
        || s.chars().anyMatch(c -> c < 32 || "\\/:*?\"<>|".indexOf(c) >= 0)
        || s.startsWith(".")
        || s.equalsIgnoreCase("未分组")
        || s.toUpperCase(Locale.ROOT).matches("(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?"))
      throw new IllegalArgumentException("分组名不可为空、保留名称或包含路径符号（最多180 UTF-8字节）");
    return s;
  }

  public static List<String> tags(String text) {
    LinkedHashSet<String> result = new LinkedHashSet<>();
    for (String value : text.split("[,，\\n]")) {
      String s = Normalizer.normalize(value.trim(), Normalizer.Form.NFC);
      if (s.isEmpty()) continue;
      if (s.codePointCount(0, s.length()) > 40 || s.chars().anyMatch(Character::isISOControl))
        throw new IllegalArgumentException("标签最多40字，不可含控制字符");
      result.add(s);
    }
    if (result.size() > 50) throw new IllegalArgumentException("每个素材最多50个标签");
    return new ArrayList<>(result);
  }

  public static List<String> union(Collection<String> a, Collection<String> b) {
    LinkedHashSet<String> result = new LinkedHashSet<>(a);
    result.addAll(b);
    return new ArrayList<>(result);
  }

  public static String hex(byte[] bytes) {
    StringBuilder out = new StringBuilder(bytes.length * 2);
    for (byte b : bytes) out.append(String.format(Locale.ROOT, "%02x", b & 255));
    return out.toString();
  }

  public record Hashes(String sha256, List<String> chunks, long size) {}

  public static Hashes hash(InputStream stream) throws IOException, NoSuchAlgorithmException {
    MessageDigest full = MessageDigest.getInstance("SHA-256");
    MessageDigest block = MessageDigest.getInstance("SHA-256");
    List<String> chunks = new ArrayList<>();
    byte[] buffer = new byte[65536];
    long size = 0;
    int inBlock = 0, n;
    while ((n = stream.read(buffer, 0, Math.min(buffer.length, CHUNK - inBlock))) != -1) {
      if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("任务已暂停");
      full.update(buffer, 0, n);
      block.update(buffer, 0, n);
      size += n;
      inBlock += n;
      if (inBlock == CHUNK) {
        chunks.add(hex(block.digest()));
        inBlock = 0;
      }
    }
    if (inBlock > 0) chunks.add(hex(block.digest()));
    return new Hashes(hex(full.digest()), chunks, size);
  }

  public static void skipFully(InputStream input, long offset) throws IOException {
    while (offset > 0) {
      long n = input.skip(offset);
      if (n > 0) offset -= n;
      else if (input.read() != -1) offset--;
      else throw new EOFException("本地文件已变化");
    }
  }

  public static String groupKey(String name) {
    return Normalizer.normalize(name, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
  }

  public static String album(String relativePath) {
    String path = relativePath.replaceAll("^/+|/+$", "").replace("/", " · ");
    String result = safeFilename(path);
    return result.equalsIgnoreCase("未分组") ? "手机 · 未分组" : result;
  }

  public static String safeFilename(String name) {
    String n =
        Normalizer.normalize(name, Normalizer.Form.NFC)
            .replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_")
            .trim();
    if (n.isBlank()
        || n.startsWith(".")
        || n.toUpperCase(Locale.ROOT).matches("(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?"))
      n = "media_" + n;
    while (n.endsWith(".") || n.endsWith(" ")) n = n.substring(0, n.length() - 1);
    String extension = n.lastIndexOf('.') > 0 ? n.substring(n.lastIndexOf('.')) : "";
    String stem = n.substring(0, n.length() - extension.length());
    if (extension.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 30) {
      stem = n;
      extension = "";
    }
    while ((stem + extension).getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 180)
      stem = stem.substring(0, stem.offsetByCodePoints(stem.length(), -1));
    return stem + extension;
  }
}
