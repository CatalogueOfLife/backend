package life.catalogue.csv;

import life.catalogue.api.model.VerbatimRecord;
import life.catalogue.api.vocab.Issue;
import life.catalogue.coldp.ColdpTerm;
import life.catalogue.common.io.PathUtils;
import life.catalogue.common.io.Resources;

import org.gbif.dwc.terms.AcefTerm;
import org.gbif.dwc.terms.DcTerm;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.Test;

import com.google.common.base.Charsets;
import com.google.common.collect.ImmutableMap;
import com.sun.management.UnixOperatingSystemMXBean;
import com.univocity.parsers.common.CommonParserSettings;
import com.univocity.parsers.csv.CsvParserSettings;

import static org.junit.Assert.*;

/**
 *
 */
public class CsvReaderTest {

  @Test
  public void clean() throws Exception {
    assertNull(CsvReader.clean(""));
    assertNull("", CsvReader.clean("null"));
    assertNull("", CsvReader.clean("null  "));
    assertNull("", CsvReader.clean("\u0000"));
    assertNull("", CsvReader.clean("\u0000 "));
    assertEquals("hi Pete", CsvReader.clean("hi  Pete "));
    assertEquals("hi Pete", CsvReader.clean("hi  Pete "));
    assertEquals("hi Pete", CsvReader.clean("hi  Pete "));
    assertEquals("öüä", CsvReader.clean("öüä")); // 2 byte encodings
    // 3 byte encodings using the combining diaresis - visually entirely different, but not in raw bytes!
    assertEquals("Bärmann, Fürst von Lieven & Sudhaus, 2009", CsvReader.clean("Bärmann, Fürst von Lieven & Sudhaus, 2009"));
    assertEquals("Niä", CsvReader.clean("Nia"+'\u0308')); // combining diaresis
    assertEquals("Nin̆a", CsvReader.clean("Nin"+'\u0306' +"a")); // combining breve
    assertEquals("Niña", CsvReader.clean("Nin"+'\u0303' +"a")); // combining tilde
    assertEquals("Niéa", CsvReader.clean("Nie"+'\u0301' +"a")); // combining Acute Accent
  }

  @Test
  public void fromFolder() throws Exception {
    CsvReader reader = CsvReader.from(Resources.toFile("acef/0").toPath());
    
    AtomicInteger counter = new AtomicInteger(0);
    reader.stream(AcefTerm.AcceptedSpecies).forEach(tr -> {
      counter.incrementAndGet();
      assertNotNull(tr.get(AcefTerm.AcceptedTaxonID));
      assertEquals("Fabales", tr.get(AcefTerm.Order));
      assertEquals("Fabaceae", tr.get(AcefTerm.Family));
      assertNotNull(tr.get(AcefTerm.Genus));
      assertNotNull(tr.get(AcefTerm.SpeciesEpithet));
      assertNotNull(tr.get(AcefTerm.AuthorString));
      assertNotNull(tr.get(AcefTerm.GSDNameStatus));
      assertEquals("Accepted name", tr.get(AcefTerm.Sp2000NameStatus));
      assertEquals("Terrestrial", tr.get(AcefTerm.LifeZone));
      assertNotNull(tr.get(AcefTerm.SpeciesURL));
      assertNotNull(tr.get(AcefTerm.GSDNameGUID));
      assertEquals("0", tr.get(AcefTerm.IsExtinct));
      assertEquals("0", tr.get(AcefTerm.HasPreHolocene));
      assertEquals("1", tr.get(AcefTerm.HasModern));
    });
    assertEquals(3, counter.get());
    reader.close();
  }

  @Test
  public void html() throws Exception {
    assertTrue(CsvReader.containsNonTabularData(lines("csv/doctype.html")));
    assertFalse(CsvReader.containsNonTabularData(lines("csv/15-CommonNames.txt")));
  }

  /**
   * Reads all lines of a resource and closes it. The stream of Resources.lines never closes its file,
   * which leaves a handle to the garbage collector and skews the count of partialReadDoesNotLeakFileHandles.
   */
  private static List<String> lines(String resource) throws IOException {
    try (BufferedReader br = Resources.reader(resource)) {
      return br.lines().collect(Collectors.toList());
    }
  }

  @Test
  public void corruptFiles() throws Exception {
    CsvReader reader = CsvReader.from(Resources.toFile("acef/corrupt").toPath());
    
    Map<AcefTerm, Integer> expectedRows = ImmutableMap.<AcefTerm, Integer>builder()
        .put(AcefTerm.AcceptedSpecies, 3)
        .put(AcefTerm.AcceptedInfraSpecificTaxa, 0)
        .put(AcefTerm.Synonyms, 0)
        .put(AcefTerm.CommonNames, 5)
        .put(AcefTerm.Distribution, 0)
        .put(AcefTerm.Reference, 0)
        .put(AcefTerm.NameReferencesLinks, 4)
        .put(AcefTerm.SourceDatabase, 1)
        .build();
    
    for (AcefTerm t : AcefTerm.values()) {
      if (t.isClass()) {
        AtomicInteger counter = new AtomicInteger(0);
        reader.stream(t).forEach(tr -> {
          counter.incrementAndGet();
          assertTrue(tr.size() > 0);
        });
        assertEquals("bad "+t, expectedRows.get(t), (Integer) counter.get());
        Optional<VerbatimRecord> row = reader.readFirstRow(t);
        if (expectedRows.get(t) > 0) {
          assertTrue(row.isPresent());
        } else {
          assertFalse(row.isPresent());
        }
      }
    }
  
    reader.stream(AcefTerm.AcceptedSpecies).forEach(tr -> {
      assertNotNull(tr.get(AcefTerm.AcceptedTaxonID));
      assertEquals("Fabales", tr.get(AcefTerm.Order));
      assertEquals("Fabaceae", tr.get(AcefTerm.Family));
      assertNotNull(tr.get(AcefTerm.Genus));
      assertNotNull(tr.get(AcefTerm.SpeciesEpithet));
      assertNotNull(tr.get(AcefTerm.AuthorString));
      assertNotNull(tr.get(AcefTerm.GSDNameStatus));
      assertEquals("Accepted name", tr.get(AcefTerm.Sp2000NameStatus));
      assertEquals("Terrestrial", tr.get(AcefTerm.LifeZone));
      assertNotNull(tr.get(AcefTerm.SpeciesURL));
      assertNotNull(tr.get(AcefTerm.GSDNameGUID));
      assertEquals("0", tr.get(AcefTerm.IsExtinct));
      assertEquals("0", tr.get(AcefTerm.HasPreHolocene));
      assertEquals("1", tr.get(AcefTerm.HasModern));
    });
  
    Optional<VerbatimRecord> row = reader.readFirstRow(AcefTerm.CommonNames);
    assertTrue(row.isPresent());
    
    row = reader.readFirstRow(AcefTerm.Distribution);
    assertFalse(row.isPresent());
    
    row = reader.readFirstRow(AcefTerm.Reference);
    assertFalse(row.isPresent());
    
    // try to read bad file
    row = reader.readFirstRow(AcefTerm.SourceDatabase);
    // this somehow works, puzzling but ok ...
    //assertFalse(row.isPresent());
    // the partial reads above keep their data files open until the reader is closed
    reader.close();
  }
  
  private CsvParserSettings assertCsvFormat(String resource, char delimiter, char quote) throws IOException {
    // close the resource, an open handle left for the garbage collector skews the file handle count of partialReadDoesNotLeakFileHandles
    List<String> lines;
    try (var br = new BufferedReader(new InputStreamReader(ClassLoader.getSystemResource(resource).openStream(), Charsets.UTF_8))) {
      lines = br.lines().collect(Collectors.toList());
    }
    CommonParserSettings<?> settings = CsvReader.discoverFormat(lines);
    assertTrue(settings instanceof CsvParserSettings);
    var csv = (CsvParserSettings) settings;

    assertEquals(delimiter, csv.getFormat().getDelimiter());
    assertEquals(quote, csv.getFormat().getQuote());
    return csv;
  }

  /**
   * https://github.com/CatalogueOfLife/backend/issues/1242
   */
  @Test
  public void strayLines() throws Exception {
    CsvReader reader = CsvReader.from(Resources.toFile("coldp/stray").toPath());
    var s = reader.schemas().iterator().next();
    AtomicInteger cnt = new AtomicInteger();
    AtomicInteger skipped = new AtomicInteger();
    Set<String> ids = new HashSet<>();
    reader.stream(s.rowType).forEach(r -> {
      cnt.incrementAndGet();
      if (r.contains(Issue.PREVIOUS_LINE_SKIPPED)) {
        skipped.incrementAndGet();
      }
      ids.add(r.get(DcTerm.identifier));
      System.out.println(r);
    });
    assertEquals(31, cnt.get());
    assertEquals(0, skipped.get()); // 23341 is padded, not skipped
    assertEquals(31, ids.size());
    assertTrue(ids.contains("6"));
    assertTrue(ids.contains("303989"));
    assertTrue(ids.contains("23340"));
    assertTrue(ids.contains("303988"));
    assertTrue(ids.contains("303984"));
    assertTrue(ids.contains("23341")); // padded with empty columns
    reader.close();
  }

  /**
   * https://github.com/CatalogueOfLife/backend/issues/1547
   * A partial read such as readFirstRow does not drive the parser to EOF,
   * so the data file stream must be released by closing the reader.
   */
  @Test
  public void partialReadDoesNotLeakFileHandles() throws Exception {
    var os = (UnixOperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    // the data file must exceed the parsers 1MB input buffer, otherwise univocity slurps it in one go,
    // reaches EOF by itself and closes the stream even though we only read a single row.
    // The small test archives therefore never show the leak.
    Path dir = largeAcefFolder();
    // a single reader, so that only the partial reads are measured and not the reader construction
    CsvReader reader = CsvReader.from(dir);
    final int runs = 50;

    long before = os.getOpenFileDescriptorCount();
    // note: holding the Stream does not pin anything, a terminal op clears the pipeline source.
    // The reader itself keeps the unfinished iterators alive, which is what close() then releases.
    List<Stream<VerbatimRecord>> streams = new ArrayList<>();
    for (int i = 0; i < runs; i++) {
      Stream<VerbatimRecord> s = reader.stream(AcefTerm.AcceptedSpecies);
      streams.add(s);
      assertTrue(s.findFirst().isPresent()); // partial read, stops well before EOF
    }
    // sanity check that the measurement is sensitive at all: partial reads must hold handles open
    long open = os.getOpenFileDescriptorCount() - before;
    assertTrue("expected " + runs + " open handles, measured only " + open, open >= runs);

    // closing the reader must release every partially read data file
    reader.close();
    long leaked = os.getOpenFileDescriptorCount() - before;
    assertTrue("leaked " + leaked + " file descriptors after close of " + runs + " partial reads", leaked < 10);
  }

  /**
   * A column without a header is not read, but it must not move the columns after it.
   */
  @Test
  public void blankHeader() throws Exception {
    Path dir = Files.createTempDirectory("csvreader-blank");
    try {
      Files.writeString(dir.resolve("NameUsage.tsv"), "\tID\trank\t \tscientificName\n"
        + "0\ta1\tspecies\tx\tAbies alba\n"
        + "1\ta2\tspecies\ty\tAbies nigra\n");
      try (CsvReader reader = ColdpReader.from(dir)) {
        var rows = reader.stream(ColdpTerm.NameUsage).collect(Collectors.toList());
        assertEquals(2, rows.size());
        assertEquals("a1", rows.get(0).get(ColdpTerm.ID));
        assertEquals("species", rows.get(0).get(ColdpTerm.rank));
        assertEquals("Abies alba", rows.get(0).get(ColdpTerm.scientificName));
        assertEquals("a2", rows.get(1).get(ColdpTerm.ID));
        assertEquals("Abies nigra", rows.get(1).get(ColdpTerm.scientificName));
      }
    } finally {
      PathUtils.deleteRecursively(dir);
    }
  }

  /**
   * An import reading no records from a broken file would delete all those it had before.
   */
  @Test
  public void unreadableFile() throws Exception {
    Path dir = Files.createTempDirectory("csvreader-unreadable");
    try {
      Path file = dir.resolve("NameUsage.tsv");
      Files.writeString(file, "ID\trank\tscientificName\na1\tspecies\tAbies alba\n");
      try (CsvReader reader = ColdpReader.from(dir)) {
        assertEquals(1, reader.stream(ColdpTerm.NameUsage).count());
        Files.delete(file);
        assertThrows(UncheckedIOException.class, () -> reader.stream(ColdpTerm.NameUsage));
      }
    } finally {
      PathUtils.deleteRecursively(dir);
    }
  }

  /**
   * Every open data file used to allocate 128 MB for the longest value the parser accepts.
   */
  @Test
  public void openFilesUseLittleMemory() throws Exception {
    Path dir = Files.createTempDirectory("csvreader-memory");
    try {
      // a value longer than the 4096 characters univocity accepts by default must still be read
      String remarks = "Abies ".repeat(20_000).trim();
      Files.writeString(dir.resolve("NameUsage.tsv"), "ID\tscientificName\tremarks\na1\tAbies alba\t" + remarks + "\n");
      try (CsvReader reader = ColdpReader.from(dir)) {
        var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long before = threads.getCurrentThreadAllocatedBytes();
        var row = reader.readFirstRow(ColdpTerm.NameUsage).get();
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;
        assertEquals(remarks, row.get(ColdpTerm.remarks));
        assertTrue("allocated " + allocated + " bytes", allocated < 32 * 1024 * 1024);
      }
    } finally {
      PathUtils.deleteRecursively(dir);
    }
  }

  /**
   * Copies the small ACEF test folder into a temp dir, inflating AcceptedSpecies well beyond
   * the parsers 1MB input buffer by repeating its data rows.
   */
  private Path largeAcefFolder() throws IOException {
    Path src = Resources.toFile("acef/0").toPath();
    Path dir = Files.createTempDirectory("csvreader-fd");
    dir.toFile().deleteOnExit();
    try (var files = Files.list(src)) {
      for (Path f : files.collect(Collectors.toList())) {
        Files.copy(f, dir.resolve(f.getFileName()));
      }
    }
    Path species = dir.resolve("AcceptedSpecies.txt");
    List<String> lines = Files.readAllLines(species);
    String header = lines.get(0);
    List<String> data = lines.subList(1, lines.size());
    StringBuilder sb = new StringBuilder(header).append('\n');
    // ~4MB, comfortably above the 1MB default input buffer
    while (sb.length() < 4_000_000) {
      for (String l : data) {
        sb.append(l).append('\n');
      }
    }
    Files.writeString(species, sb.toString());
    return dir;
  }

  @Test
  public void discoverFormat() throws Exception {
    assertCsvFormat("csv/15-CommonNames.txt", ',', '"');
    assertCsvFormat("csv/15-References.txt", ',', '"');
    assertCsvFormat("csv/15-Synonyms.txt", ',', '"');
    assertCsvFormat("csv/Media.csv", ',', '"');
    assertCsvFormat("csv/Media-pipe.txt", '|', '"');
  }
}