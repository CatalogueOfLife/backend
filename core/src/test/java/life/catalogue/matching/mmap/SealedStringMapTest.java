package life.catalogue.matching.mmap;

import life.catalogue.common.io.TempFile;

import java.io.File;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.Test;

import static org.junit.Assert.*;

public class SealedStringMapTest {

  @Test
  public void multimap() throws IOException {
    try (var dir = TempFile.directory(); Arena arena = Arena.ofShared()) {
      File f = new File(dir.file, "ids.bin");
      try (var w = new SealedStringMap.Writer(dir.file)) {
        w.put("urn:lsid:marinespecies.org:taxname:105838", "S1\tAbies alba");
        w.put("2006-1", "S2");
        w.put("2006-1", "S3");
        w.put("Ärger", "umlaut");
        w.put("", "empty key");
        w.put("a", "");
        assertEquals(6, w.size());
        w.write(f);
      }
      var map = SealedStringMap.open(f, arena);
      assertEquals(6, map.size());
      assertEquals(List.of("S1\tAbies alba"), map.get("urn:lsid:marinespecies.org:taxname:105838"));
      assertEquals(List.of("S2", "S3"), map.get("2006-1").stream().sorted().toList());
      assertEquals("umlaut", map.getFirst("Ärger"));
      assertEquals("empty key", map.getFirst(""));
      assertEquals("", map.getFirst("a"));
      assertEquals(List.of(), map.get("2006"));
      assertEquals(List.of(), map.get("2006-10"));
      assertNull(map.getFirst("zzz"));
      assertNull(map.getFirst(null));
    }
  }

  /**
   * Many keys, written in random order, are all found again with their values.
   */
  @Test
  public void many() throws IOException {
    try (var dir = TempFile.directory(); Arena arena = Arena.ofShared()) {
      File f = new File(dir.file, "many.bin");
      Map<String, String> expected = new TreeMap<>();
      var rnd = new java.util.Random(7);
      try (var w = new SealedStringMap.Writer(dir.file)) {
        for (int i = 0; i < 50_000; i++) {
          String k = Integer.toString(rnd.nextInt(1_000_000_000), 36);
          if (expected.putIfAbsent(k, "v" + i) == null) {
            w.put(k, "v" + i);
          }
        }
        w.write(f);
      }
      var map = SealedStringMap.open(f, arena);
      assertEquals(expected.size(), map.size());
      for (var e : expected.entrySet()) {
        assertEquals(e.getKey(), e.getValue(), map.getFirst(e.getKey()));
      }
      assertNull(map.getFirst("not-there"));
    }
  }

  @Test
  public void empty() throws IOException {
    try (var dir = TempFile.directory(); Arena arena = Arena.ofShared()) {
      File f = new File(dir.file, "empty.bin");
      try (var w = new SealedStringMap.Writer(dir.file)) {
        w.write(f);
      }
      var map = SealedStringMap.open(f, arena);
      assertEquals(0, map.size());
      assertNull(map.getFirst("x"));
    }
  }

  @Test(expected = IOException.class)
  public void noMap() throws IOException {
    try (var dir = TempFile.directory(); Arena arena = Arena.ofShared()) {
      File f = new File(dir.file, "nonsense.bin");
      java.nio.file.Files.writeString(f.toPath(), "no map at all, but long enough for a header");
      SealedStringMap.open(f, arena);
    }
  }
}
