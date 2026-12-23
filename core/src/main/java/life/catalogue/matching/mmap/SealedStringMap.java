package life.catalogue.matching.mmap;

import java.io.File;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import javax.annotation.Nullable;

import org.apache.commons.io.FileUtils;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongArrays;

/**
 * An immutable, memory mapped multimap of strings, written once by a {@link Writer} and only read afterwards.
 * Keys are kept sorted as UTF-8 bytes and found by binary search, so a key may have several values.
 * Little endian layout:
 * <pre>
 * header   magic, version, long n, long blobLen, 8 reserved bytes
 * long[n]  offsets of the records into the blob, sorted by key
 * blob     records of int keyLen, key, int valueLen, value
 * </pre>
 */
public final class SealedStringMap {
  static final int MAGIC = 0x434C5353; // CLSS
  static final int VERSION = 1;
  static final int HEADER = 32;

  private final MemorySegment seg;
  private final long n;
  private final long blob;

  private SealedStringMap(MemorySegment seg) throws IOException {
    this.seg = seg;
    if (seg.byteSize() < HEADER || seg.get(MmapIO.INT, 0) != MAGIC) {
      throw new IOException("No sealed string map");
    }
    if (seg.get(MmapIO.INT, 4) != VERSION) {
      throw new IOException("Sealed string map of another version " + seg.get(MmapIO.INT, 4));
    }
    n = seg.get(MmapIO.LONG, 8);
    long blobLen = seg.get(MmapIO.LONG, 16);
    blob = HEADER + 8 * n;
    if (n < 0 || blobLen < 0 || blob + blobLen != seg.byteSize()) {
      throw new IOException("Corrupt sealed string map of " + seg.byteSize() + " bytes");
    }
  }

  /**
   * Maps a file read only. The mapping lives as long as the arena.
   */
  public static SealedStringMap open(File f, Arena arena) throws IOException {
    return new SealedStringMap(MmapIO.map(f, arena, false));
  }

  public static SealedStringMap open(MemorySegment seg) throws IOException {
    return new SealedStringMap(seg);
  }

  /**
   * @return the number of key value pairs
   */
  public long size() {
    return n;
  }

  /**
   * @return all values of the key, empty if there are none
   */
  public List<String> get(@Nullable String key) {
    if (key == null || n == 0) {
      return List.of();
    }
    byte[] k = key.getBytes(StandardCharsets.UTF_8);
    long i = lowerBound(k);
    List<String> values = new ArrayList<>(1);
    for (; i < n; i++) {
      long rec = record(i);
      if (compareKey(rec, k) != 0) break;
      values.add(value(rec));
    }
    return values;
  }

  /**
   * @return the first value of the key, null if there is none
   */
  @Nullable
  public String getFirst(@Nullable String key) {
    if (key == null || n == 0) {
      return null;
    }
    byte[] k = key.getBytes(StandardCharsets.UTF_8);
    long i = lowerBound(k);
    if (i < n) {
      long rec = record(i);
      if (compareKey(rec, k) == 0) {
        return value(rec);
      }
    }
    return null;
  }

  private long lowerBound(byte[] k) {
    long lo = 0, hi = n;
    while (lo < hi) {
      long mid = (lo + hi) >>> 1;
      if (compareKey(record(mid), k) < 0) lo = mid + 1; else hi = mid;
    }
    return lo;
  }

  private long record(long i) {
    return blob + seg.get(MmapIO.LONG, HEADER + 8 * i);
  }

  /**
   * Compares the key of a record with the given key as unsigned bytes.
   */
  private int compareKey(long rec, byte[] k) {
    int len = seg.get(MmapIO.INT, rec);
    return compare(seg, rec + 4, len, k);
  }

  static int compare(MemorySegment seg, long off, int len, byte[] k) {
    int min = Math.min(len, k.length);
    for (int i = 0; i < min; i++) {
      int c = Byte.toUnsignedInt(seg.get(MmapIO.BYTE, off + i)) - Byte.toUnsignedInt(k[i]);
      if (c != 0) return c;
    }
    return Integer.compare(len, k.length);
  }

  private String value(long rec) {
    int klen = seg.get(MmapIO.INT, rec);
    long voff = rec + 4 + klen;
    int vlen = seg.get(MmapIO.INT, voff);
    byte[] b = new byte[vlen];
    MemorySegment.copy(seg, MmapIO.BYTE, voff + 4, b, 0, vlen);
    return new String(b, StandardCharsets.UTF_8);
  }

  /**
   * Collects key value pairs in a temporary file and seals them into a map file. Thread safe.
   */
  public static class Writer implements AutoCloseable {
    private final File tmp;
    private MmapIO.LeOut out;
    private final LongArrayList offsets = new LongArrayList();
    private long pos = 0;

    /**
     * @param tmpDir the directory for the temporary file
     */
    public Writer(File tmpDir) throws IOException {
      FileUtils.forceMkdir(tmpDir);
      tmp = File.createTempFile("sealed-", ".tmp", tmpDir);
      out = new MmapIO.LeOut(tmp);
    }

    public synchronized void put(String key, String value) {
      byte[] k = key.getBytes(StandardCharsets.UTF_8);
      byte[] v = value.getBytes(StandardCharsets.UTF_8);
      try {
        out.writeInt(k.length);
        out.write(k);
        out.writeInt(v.length);
        out.write(v);
      } catch (IOException e) {
        throw new RuntimeException("Failed to write to " + tmp, e);
      }
      offsets.add(pos);
      pos += 8L + k.length + v.length;
    }

    public synchronized long size() {
      return offsets.size();
    }

    /**
     * Writes the sorted map file. The writer cannot be used afterwards.
     */
    public synchronized void write(File f) throws IOException {
      out.close();
      out = null;
      long[] offs = offsets.toLongArray();
      // shared, as the parallel sort reads the records from pool threads
      try (Arena arena = Arena.ofShared()) {
        final MemorySegment src = pos == 0 ? MemorySegment.NULL : MmapIO.map(tmp, arena, false);
        if (pos > 0) {
          LongArrays.parallelQuickSort(offs, (a, b) -> compareRecords(src, a, b));
        }
        try (var w = new MmapIO.LeOut(f)) {
          w.writeInt(MAGIC);
          w.writeInt(VERSION);
          w.writeLong(offs.length);
          w.writeLong(pos);
          w.writeLong(0);
          // the records are copied in key order, so their new offsets are a running sum
          long p = 0;
          for (long o : offs) {
            w.writeLong(p);
            p += recordLength(src, o);
          }
          byte[] buf = new byte[0];
          for (long o : offs) {
            int len = (int) recordLength(src, o);
            if (buf.length < len) buf = new byte[Math.max(len, 1024)];
            MemorySegment.copy(src, MmapIO.BYTE, o, buf, 0, len);
            w.write(len == buf.length ? buf : java.util.Arrays.copyOf(buf, len));
          }
        }
      }
    }

    private static long recordLength(MemorySegment src, long o) {
      int klen = src.get(MmapIO.INT, o);
      int vlen = src.get(MmapIO.INT, o + 4 + klen);
      return 8L + klen + vlen;
    }

    private static int compareRecords(MemorySegment src, long a, long b) {
      int la = src.get(MmapIO.INT, a);
      int lb = src.get(MmapIO.INT, b);
      int min = Math.min(la, lb);
      for (int i = 0; i < min; i++) {
        int c = Byte.toUnsignedInt(src.get(MmapIO.BYTE, a + 4 + i)) - Byte.toUnsignedInt(src.get(MmapIO.BYTE, b + 4 + i));
        if (c != 0) return c;
      }
      return Integer.compare(la, lb);
    }

    @Override
    public synchronized void close() {
      if (out != null) {
        try {
          out.close();
        } catch (IOException e) {
          // ignore, the file is deleted anyway
        }
        out = null;
      }
      FileUtils.deleteQuietly(tmp);
    }
  }
}
