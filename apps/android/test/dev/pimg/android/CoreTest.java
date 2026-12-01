package dev.pimg.android;

import java.io.*;
import java.util.*;

public final class CoreTest {
  public static void main(String[] args) throws Exception {
    assert Core.origin("https://192.168.1.4:18443/").equals("https://192.168.1.4:18443");
    for (String url :
        List.of("http://x", "https://a@x", "https://x/path", "https://x?key=secret")) {
      boolean bad = false;
      try {
        Core.origin(url);
      } catch (IllegalArgumentException e) {
        bad = true;
      }
      assert bad;
    }
    for (String g : List.of("../x", "CON", "", "x/y", "x.")) {
      boolean bad = false;
      try {
        Core.groupName(g);
      } catch (IllegalArgumentException e) {
        bad = true;
      }
      assert bad;
    }
    assert Core.tags("a，b,a\n c ").equals(List.of("a", "b", "c"));
    assert Core.union(List.of("old", "common"), List.of("new", "common"))
        .equals(List.of("old", "common", "new"));
    byte[] data = new byte[Core.CHUNK + 31];
    new Random(1).nextBytes(data);
    Core.Hashes hash = Core.hash(new ByteArrayInputStream(data));
    assert hash.size() == data.length;
    assert hash.chunks().size() == 2;
    assert hash.chunks()
        .get(0)
        .equals(Core.hash(new ByteArrayInputStream(Arrays.copyOf(data, Core.CHUNK))).sha256());
    InputStream slow =
        new ByteArrayInputStream(data) {
          public long skip(long n) {
            return 0;
          }
        };
    Core.skipFully(slow, Core.CHUNK);
    assert slow.read() == (data[Core.CHUNK] & 255);
    boolean eof = false;
    try {
      Core.skipFully(new ByteArrayInputStream(new byte[1]), 2);
    } catch (EOFException e) {
      eof = true;
    }
    assert eof;
    assert !Core.safeFilename("../../foo.png").contains("/");
    System.out.println(
        "PASS: origin, group names, tag union, chunk hashes, exact seek, safe names (7 suites)");
  }
}
