package life.catalogue.common.io;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.zip.CRC32;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import org.apache.commons.io.IOUtils;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class CompressionUtilTest {

  /**
   * The parallel writer deflates entries on several threads and emits them in completion order, so it must
   * still produce an archive with exactly the same entries and content as the single threaded one.
   */
  @Test
  public void zipDirParallel() throws IOException {
    try (var src = TempFile.directory()) {
      // enough files and enough bytes that more than one thread actually gets work
      for (int i = 0; i < 25; i++) {
        File f = new File(src.file, "sub" + (i % 3) + "/file" + i + ".tsv");
        f.getParentFile().mkdirs();
        Files.writeString(f.toPath(), ("col:ID\tcol:name\n" + i + "\tAbies alba " + i + "\n").repeat(500));
      }

      try (var seqZip = new TempFile(); var parZip = new TempFile();
           var seqDir = TempFile.directory(); var parDir = TempFile.directory()) {
        CompressionUtil.zipDir(src.file, seqZip.file, true, 6, 1);
        CompressionUtil.zipDir(src.file, parZip.file, true, 6, 4);

        CompressionUtil.decompressFile(seqDir.file, seqZip.file);
        CompressionUtil.decompressFile(parDir.file, parZip.file);
        assertEquals(relativeContents(seqDir.file), relativeContents(parDir.file));
        // and it really did unpack the 25 files, not an empty archive compared to another empty one
        assertEquals(25, relativeContents(parDir.file).size());
      }
    }
  }

  private static Map<String, String> relativeContents(File dir) throws IOException {
    Map<String, String> byPath = new TreeMap<>();
    try (var paths = Files.walk(dir.toPath())) {
      for (var p : paths.filter(Files::isRegularFile).collect(Collectors.toList())) {
        byPath.put(dir.toPath().relativize(p).toString(), Files.readString(p));
      }
    }
    return byPath;
  }

  /**
   * A single root folder is removed and its content moved up, also when its name holds characters with a meaning in a regex
   */
  @Test
  public void removeRootFolderWithRegexChars() throws IOException {
    try (var src = TempFile.directory(); var zip = new TempFile(); var dir = TempFile.directory()) {
      File root = new File(src.file, "data (v2)+[x]$");
      Files.createDirectories(new File(root, "sub").toPath());
      Files.writeString(new File(root, "taxa.csv").toPath(), "ID,name\n1,Abies\n");
      Files.writeString(new File(root, "sub/names.csv").toPath(), "ID,name\n2,Pinus\n");
      CompressionUtil.zipDir(src.file, zip.file, true);

      CompressionUtil.decompressFile(dir.file, zip.file);
      assertEquals(Map.of("taxa.csv", "ID,name\n1,Abies\n", "sub/names.csv", "ID,name\n2,Pinus\n"), relativeContents(dir.file));
    }
  }

  @Test
  public void unzipFile() throws IOException {
    for (String fn : List.of("bdj.archive", "mac.zip", "single.gz", "single.zip", "subdir.tar", "subdir.tgz", "subdir.zip")) {
      try (var dir = TempFile.directory();
           var arch = new TempFile()) {
        try (OutputStream out = Files.newOutputStream(arch.file.toPath())) {
          IOUtils.copy(Resources.stream("archives/"+fn), out);
        }
        var rf = Resources.toFile("archives/"+fn);
        var resuls = CompressionUtil.decompressFile(dir.file, rf);

        switch (fn){
          case "single.gz":
            assertEquals(fn, 1, resuls.size());
            assertEquals(fn, "single", resuls.get(0).getName());
            break;
          case "single.zip":
            assertEquals(fn, 1, resuls.size());
            assertEquals(fn, "taxa.csv", resuls.get(0).getName());
            break;
          default:
            assertTrue(fn, resuls.size() > 1);
        }

        if (fn.startsWith("subdir")) {
          var names = resuls.stream().map(this::extractBaseName).collect(Collectors.toSet());
          assertTrue(fn, names.size() > 1);
          assertTrue(fn, names.contains("treatments/Hind2013.txt"));
        }
      }
    }
  }

  private static final String TREE = IntStream.range(0, 5000)
    .mapToObj(i -> "Abies alba" + i + " Mill. [species]\n")
    .collect(Collectors.joining());

  /**
   * A file that is no archive is copied completely, compressed or not. The first 8kb used to be missing,
   * which the detection of the archive format had read already.
   */
  @Test
  public void singleFile() throws IOException {
    try (var plain = new TempFile(); var gz = new TempFile(); var dir = TempFile.directory()) {
      for (String content : List.of("Abies alba [species]\n", TREE)) {
        Files.writeString(plain.file.toPath(), content);
        var files = CompressionUtil.decompressFile(dir.file, plain.file);
        assertEquals(1, files.size());
        assertEquals(content, Files.readString(files.get(0).toPath()));

        gzip(gz.file, content);
        files = CompressionUtil.decompressFile(dir.file, gz.file);
        assertEquals(1, files.size());
        assertEquals(content, Files.readString(files.get(0).toPath()));
      }
    }
  }

  /**
   * A download that broke off must not be taken for an archive with fewer files or records.
   */
  @Test
  public void truncated() throws IOException {
    try (var zip = new TempFile(); var gz = new TempFile(); var cut = new TempFile(); var dir = TempFile.directory()) {
      zip(zip.file, StandardCharsets.UTF_8, ZipOutputStream.DEFLATED, "NameUsage.tsv", "VernacularName.tsv", "Distribution.tsv");
      assertEquals(3, CompressionUtil.decompressFile(dir.file, zip.file).size());
      gzip(gz.file, TREE);

      for (File archive : List.of(zip.file, gz.file)) {
        byte[] bytes = Files.readAllBytes(archive.toPath());
        for (int percent : new int[]{10, 34, 55, 90, 99}) {
          Files.write(cut.file.toPath(), Arrays.copyOf(bytes, bytes.length * percent / 100));
          assertDamaged(dir.file, cut.file);
        }
      }
      // cut exactly after the first entry, where reading it as a stream sees nothing wrong
      byte[] bytes = Files.readAllBytes(zip.file.toPath());
      int second = indexOf(bytes, new byte[]{'P', 'K', 3, 4}, 4);
      Files.write(cut.file.toPath(), Arrays.copyOf(bytes, second));
      assertDamaged(dir.file, cut.file);
    }
  }

  /**
   * Broken content can only be told by the checksum if the entry is not compressed.
   */
  @Test
  public void brokenContent() throws IOException {
    try (var zip = new TempFile(); var dir = TempFile.directory()) {
      for (int method : new int[]{ZipOutputStream.DEFLATED, ZipOutputStream.STORED}) {
        zip(zip.file, StandardCharsets.UTF_8, method, "NameUsage.tsv", "VernacularName.tsv");
        byte[] bytes = Files.readAllBytes(zip.file.toPath());
        Arrays.fill(bytes, 5000, 6000, (byte) 0);
        Files.write(zip.file.toPath(), bytes);
        assertDamaged(dir.file, zip.file);
      }
    }
  }

  /**
   * Java refuses to open zip archives with entry names that are not in UTF8, but they are fine otherwise.
   */
  @Test
  public void latin1EntryNames() throws IOException {
    try (var zip = new TempFile(); var dir = TempFile.directory()) {
      zip(zip.file, StandardCharsets.ISO_8859_1, ZipOutputStream.DEFLATED, "K\u00e4fer.tsv", "taxa.tsv");
      assertThrows(ZipException.class, () -> new ZipFile(zip.file));
      var files = CompressionUtil.decompressFile(dir.file, zip.file);
      assertEquals(2, files.size());
      for (File f : files) {
        assertEquals(TREE, Files.readString(f.toPath()));
      }
    }
  }

  private static void assertDamaged(File dir, File archive) {
    assertThrows(IOException.class, () -> CompressionUtil.decompressFile(dir, archive));
  }

  private static int indexOf(byte[] bytes, byte[] pattern, int start) {
    for (int i = start; i < bytes.length - pattern.length; i++) {
      if (Arrays.equals(bytes, i, i + pattern.length, pattern, 0, pattern.length)) {
        return i;
      }
    }
    throw new IllegalArgumentException("pattern not found");
  }

  private static void gzip(File file, String content) throws IOException {
    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(file.toPath()))) {
      out.write(content.getBytes(StandardCharsets.UTF_8));
    }
  }

  private static void zip(File file, Charset nameCharset, int method, String... names) throws IOException {
    final byte[] content = TREE.getBytes(StandardCharsets.UTF_8);
    final CRC32 crc = new CRC32();
    crc.update(content);
    try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(file.toPath()), nameCharset)) {
      for (String name : names) {
        ZipEntry entry = new ZipEntry(name);
        entry.setMethod(method);
        entry.setSize(content.length);
        entry.setCrc(crc.getValue());
        out.putNextEntry(entry);
        out.write(content);
        out.closeEntry();
      }
    }
  }

  String extractBaseName(File f) {
    Pattern p = Pattern.compile("/tmp/col/[0-9a-f-]+/");
    return p.matcher(f.getAbsolutePath()).replaceFirst("");
  }
}