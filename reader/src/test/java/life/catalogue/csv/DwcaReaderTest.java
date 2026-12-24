package life.catalogue.csv;

import life.catalogue.api.util.VocabularyUtils;
import life.catalogue.common.io.*;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;

import org.gbif.dwc.terms.*;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Ignore;
import org.junit.jupiter.api.Disabled;
import org.junit.Test;

import com.univocity.parsers.tsv.TsvFormat;

import static org.junit.Assert.*;

/**
 *
 */
public class DwcaReaderTest {
  public static final Term TERM_CoL_name = new UnknownTerm(URI.create("http://unknown.org/CoL_name"), false);

  /**
   * meta.xml comes with user supplied archives and must never resolve an external entity, see gbif/informatics#85 (A4).
   */
  @Test
  public void externalEntitiesRejected() throws Exception {
    Path dir = Files.createTempDirectory("dwca-xxe");
    Path secret = Files.createTempFile("secret", ".txt");
    try {
      Files.writeString(secret, "TOP-SECRET-CONTENT");
      Files.writeString(dir.resolve("taxa.txt"), "id\tscientificName\n1\tAbies alba\n");
      Files.writeString(dir.resolve(DwcaReader.META_FN), "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
        "<!DOCTYPE archive [<!ENTITY xxe SYSTEM \"" + secret.toUri() + "\">]>\n" +
        "<archive xmlns=\"http://rs.tdwg.org/dwc/text/\">\n" +
        "<core encoding=\"UTF-8\" fieldsTerminatedBy=\"\\t\" ignoreHeaderLines=\"1\" rowType=\"http://rs.tdwg.org/dwc/terms/Taxon\">\n" +
        "<files><location>taxa.txt</location></files><id index=\"0\"/>\n" +
        "<field index=\"1\" term=\"http://rs.tdwg.org/dwc/terms/scientificName\" default=\"&xxe;\"/>\n" +
        "</core></archive>");
      var e = assertThrows(SourceInvalidException.class, () -> DwcaReader.from(dir));
      assertFalse(String.valueOf(e.getMessage()).contains("TOP-SECRET-CONTENT"));
    } finally {
      Files.deleteIfExists(secret);
      PathUtils.deleteRecursively(dir);
    }
  }

  /**
   * The files listed in meta.xml have to be part of the archive.
   */
  @Test
  public void onlyFilesOfTheArchive() throws Exception {
    Path parent = Files.createTempDirectory("dwca-files");
    try {
      Path dir = Files.createDirectories(parent.resolve("archive"));
      Files.createDirectories(dir.resolve("data"));
      final String data = "id\tscientificName\n1\tAbies alba\n";
      Path outside = Files.writeString(parent.resolve("outside.txt"), data);
      Path outsideMeta = Files.writeString(parent.resolve("outside.xml"), "<eml/>");
      Files.createSymbolicLink(dir.resolve("link.txt"), outside);
      Files.writeString(dir.resolve("data/taxa.txt"), data);
      Files.writeString(dir.resolve("data/meta-eml.xml"), "<eml/>");

      for (String file : List.of(outside.toString(), "../outside.txt", "data/../../outside.txt", "link.txt", "data", "missing.txt")) {
        writeMeta(dir, "data/meta-eml.xml", file);
        assertThrows(file, IllegalArgumentException.class, () -> DwcaReader.from(dir));
      }

      for (String metadata : List.of(outsideMeta.toString(), "../outside.xml", "missing.xml")) {
        writeMeta(dir, metadata, "data/taxa.txt");
        assertTrue(metadata, DwcaReader.from(dir).getMetadataFile().isEmpty());
      }

      writeMeta(dir, "data/meta-eml.xml", "data/taxa.txt");
      try (DwcaReader reader = DwcaReader.from(dir)) {
        assertEquals(dir.resolve("data/meta-eml.xml"), reader.getMetadataFile().get());
        assertEquals("Abies alba", reader.readFirstRow(DwcTerm.Taxon).get().get(DwcTerm.scientificName));
      }
    } finally {
      PathUtils.deleteRecursively(parent);
    }
  }

  private static void writeMeta(Path dir, String metadata, String location) throws IOException {
    Files.writeString(dir.resolve(DwcaReader.META_FN), "<archive xmlns=\"http://rs.tdwg.org/dwc/text/\" metadata=\"" + metadata + "\">\n" +
      "<core encoding=\"UTF-8\" fieldsTerminatedBy=\"\\t\" ignoreHeaderLines=\"1\" rowType=\"http://rs.tdwg.org/dwc/terms/Taxon\">\n" +
      "<files><location>" + location + "</location></files><id index=\"0\"/>\n" +
      "<field index=\"1\" term=\"http://rs.tdwg.org/dwc/terms/scientificName\"/>\n" +
      "</core></archive>");
  }

  @Test
  public void metaIF() throws Exception {
    DwcaReader reader = DwcaReader.from(Resources.toPath("dwca/0"));
    
    assertEquals(1, reader.size());
    assertEquals(DwcTerm.Taxon, reader.coreRowType());
    assertEquals(15, reader.coreSchema().columns.size());
    assertTrue(reader.coreSchema().hasTerm(DwcaTerm.ID));
    
    AtomicInteger counter = new AtomicInteger(0);
    reader.stream(DwcTerm.Taxon).forEach(tr -> {
      counter.incrementAndGet();
      assertNotNull(tr.get(DwcTerm.scientificName));
    });
    assertEquals(3, counter.get());
  }

  @Test
  public void inat() throws Exception {
    DwcaReader reader = DwcaReader.from(Resources.toPath("dwca/inat"));

    assertEquals(2, reader.size());
    assertEquals(DwcTerm.Taxon, reader.coreRowType());
    assertEquals(16, reader.coreSchema().columns.size());
    assertTrue(reader.coreSchema().hasTerm(DwcaTerm.ID));

    AtomicInteger counter = new AtomicInteger(0);
    reader.stream(DwcTerm.Taxon).forEach(tr -> {
      counter.incrementAndGet();
      assertNotNull(tr.get(DwcTerm.scientificName));
    });
    assertEquals(9, counter.get());

    // make sure we can stream vernacular names with hundreds of source files
    var vOpt = reader.schema(GbifTerm.VernacularName);
    assertTrue(vOpt.isPresent());
    var vSchema = vOpt.get();
    assertEquals(10, vSchema.columns.size());
    assertTrue(vSchema.hasTerm(DwcaTerm.ID));

    counter.set(0);
    reader.stream(GbifTerm.VernacularName).forEach(tr -> {
      counter.incrementAndGet();
      assertNotNull(tr.get(DwcTerm.vernacularName));
    });
    assertEquals(5694, counter.get());
  }
  
  @Test
  public void dwca1() throws Exception {
    DwcaReader reader = DwcaReader.from(Resources.toPath("dwca/1"));
    
    assertEquals(1, reader.size());
    assertEquals(DwcTerm.Taxon, reader.coreRowType());
    assertEquals(7, reader.coreSchema().size());
    assertTrue(reader.coreSchema().hasTerm(DwcTerm.taxonID));
    assertTrue(reader.coreSchema().hasTerm(DwcTerm.parentNameUsageID));
    assertTrue(reader.coreSchema().hasTerm(DwcTerm.acceptedNameUsageID));
    assertTrue(reader.coreSchema().hasTerm(DwcTerm.originalNameUsageID));
    assertTrue(reader.coreSchema().hasTerm(DwcTerm.scientificName));
    assertTrue(reader.coreSchema().hasTerm(DwcTerm.taxonRank));
    
    AtomicInteger counter = new AtomicInteger(0);
    reader.stream(DwcTerm.Taxon).forEach(tr -> {
      counter.incrementAndGet();
      assertNotNull(tr.get(DwcTerm.taxonID));
      assertNotNull(tr.get(DwcaTerm.ID));
      assertEquals(tr.get(DwcaTerm.ID), tr.get(DwcTerm.taxonID));
      assertNotNull(tr.get(DwcTerm.scientificName));
    });
    assertEquals(21, counter.get());
  }

  /**
   * EEA redlist file with unknown term columns
   */
  @Test
  public void dwca37() throws Exception {
    DwcaReader reader = DwcaReader.from(Resources.toPath("dwca/37"));

    assertEquals(1, reader.size());
    assertEquals(DwcTerm.Taxon, reader.coreRowType());
    assertEquals(13, reader.coreSchema().size());
    assertTrue(reader.coreSchema().hasTerm(TERM_CoL_name));
    assertTrue(reader.coreSchema().hasTerm(DwcTerm.scientificName));
    assertTrue(reader.coreSchema().hasTerm(DwcTerm.taxonRank));
  }

  @Test
  public void dwca6() throws Exception {
    DwcaReader reader = DwcaReader.from(Resources.toPath("dwca/6"));
    
    assertEquals(1, reader.size());
    assertEquals(DwcTerm.Taxon, reader.coreRowType());
    assertEquals(16, reader.coreSchema().size());
    assertTrue(reader.coreSchema().hasTerm(DwcaTerm.ID));
    assertFalse(reader.coreSchema().hasTerm(DwcTerm.taxonID));
    
    AtomicInteger counter = new AtomicInteger(0);
    reader.stream(DwcTerm.Taxon).forEach(tr -> {
      counter.incrementAndGet();
      assertNotNull(tr.get(DwcTerm.scientificName));
      assertNotNull(tr.get(DwcaTerm.ID));
    });
    assertEquals(226, counter.get());
    
    assertTrue(reader.coreSchema().hasTerm(DwcTerm.scientificName));
    assertTrue(reader.coreSchema().hasTerm(DwcTerm.taxonRank));
  }

  @Test
  public void dwca41() throws Exception {
    DwcaReader reader = DwcaReader.from(Resources.toPath("dwca/41"));

    assertTrue(reader.coreSchema().isTsv());
    TsvFormat format = (TsvFormat) reader.coreSchema().settings.getFormat();
    assertEquals('\n', format.getNormalizedNewline());
  }

  @Test
  public void dwca52() throws Exception {
    DwcaReader reader = DwcaReader.from(Resources.toPath("dwca/52"));

    assertTrue(reader.coreSchema().isTsv());

    final AtomicInteger counter = new AtomicInteger(0);
    reader.stream(DwcTerm.Taxon).forEach(tr -> {
      counter.incrementAndGet();
      assertNotNull(tr.get(DwcTerm.scientificName));
      assertNotNull(tr.get(DwcaTerm.ID));
    });
    assertEquals(11, counter.get());
  }

  @Test
  public void dwca14() throws Exception {
    DwcaReader reader = DwcaReader.from(Resources.toPath("dwca/14"));
    
    assertEquals(2, reader.size());
    assertEquals(DwcTerm.Taxon, reader.coreRowType());
    assertTrue(reader.coreSchema().hasTerm(DwcaTerm.ID));
    assertFalse(reader.coreSchema().hasTerm(DwcTerm.taxonID));
    assertEquals(19, reader.coreSchema().size());
    
    assertTrue(reader.hasData(DwcTerm.MeasurementOrFact));
    assertTrue(reader.schema(DwcTerm.MeasurementOrFact).get().hasTerm(DwcaTerm.ID));
    assertEquals(9, reader.schema(DwcTerm.MeasurementOrFact).get().size());
    
    final AtomicInteger counter = new AtomicInteger(0);
    reader.stream(DwcTerm.Taxon).forEach(tr -> {
      counter.incrementAndGet();
      assertNotNull(tr.get(DwcTerm.scientificName));
      assertNotNull(tr.get(DwcaTerm.ID));
    });
    assertEquals(10, counter.get());
    
    counter.set(0);
    reader.stream(DwcTerm.MeasurementOrFact).forEach(tr -> {
      counter.incrementAndGet();
      assertNotNull(tr.get(DwcaTerm.ID));
      assertNotNull(tr.get(DwcTerm.measurementValue));
    });
    assertEquals(128, counter.get());
  }
  
  @Test
  public void dwca24() throws Exception {
    DwcaReader reader = DwcaReader.from(Resources.toPath("dwca/24"));
    
    assertEquals(5, reader.size());
    assertEquals(DwcTerm.Taxon, reader.coreRowType());
    assertEquals(7, reader.coreSchema().size());
    assertTrue(reader.coreSchema().hasTerm(DwcaTerm.ID));
    
    assertTrue(reader.hasData(GbifTerm.Distribution));
    assertEquals(8, reader.schema(GbifTerm.Distribution).get().size());
    
    assertTrue(reader.hasData(GbifTerm.VernacularName));
    assertEquals(6, reader.schema(GbifTerm.VernacularName).get().size());
  
    assertTrue(reader.hasData(GbifTerm.Description));
    assertEquals(5, reader.schema(GbifTerm.Description).get().size());
  
    assertTrue(reader.hasData(GbifTerm.Multimedia));
    assertEquals(7, reader.schema(GbifTerm.Multimedia).get().size());

    final AtomicInteger counter = new AtomicInteger(0);
    reader.stream(DwcTerm.Taxon).forEach(tr -> {
      counter.incrementAndGet();
      assertNotNull(tr.get(DwcTerm.scientificName));
      assertEquals(tr.get(DwcaTerm.ID), tr.get(DwcTerm.taxonID));
    });
    assertEquals(5, counter.get());
    
    counter.set(0);
    reader.stream(GbifTerm.Distribution).forEach(tr -> {
      counter.incrementAndGet();
      assertNotNull(tr.get(DwcaTerm.ID));
      assertEquals("present", tr.get(DwcTerm.occurrenceStatus));
    });
    assertEquals(13, counter.get());
    
    counter.set(0);
    final Term countOnMe = VocabularyUtils.TF.findPropertyTerm("http://my.org/dont/count/on/me");
    reader.stream(GbifTerm.VernacularName).forEach(tr -> {
      counter.incrementAndGet();
      assertNotNull(tr.get(DwcaTerm.ID));
      assertEquals("xyz", tr.get(countOnMe));
    });
    assertEquals(7, counter.get());
  
    counter.set(0);
    reader.stream(GbifTerm.Description).forEach(tr -> {
      counter.incrementAndGet();
      assertNotNull(tr.get(DwcaTerm.ID));
      assertNotNull(tr.get(DwcTerm.taxonID));
      assertNotNull(tr.get(DcTerm.description));
    });
    assertEquals(3, counter.get());
    
    counter.set(0);
    reader.stream(GbifTerm.Multimedia).forEach(tr -> {
      counter.incrementAndGet();
      assertNotNull(tr.get(DwcaTerm.ID));
      assertNotNull(tr.get(DwcTerm.taxonID));
      assertNotNull(tr.get(DcTerm.identifier));
    });
    assertEquals(1, counter.get());
  }
  
  /**
   * WoRMS meta.xml
   */
  @Test
  public void dwca25() throws Exception {
    DwcaReader reader = DwcaReader.from(Resources.toPath("dwca/25"));
    
    assertEquals(2, reader.size());
    assertEquals(DwcTerm.Taxon, reader.coreRowType());
    assertTrue(reader.coreSchema().isTsv());
    assertEquals(30, reader.coreSchema().size());
    assertTrue(reader.coreSchema().hasTerm(DwcaTerm.ID));
    
    
    final AtomicInteger counter = new AtomicInteger(0);
    reader.stream(DwcTerm.Taxon).forEach(tr -> {
      counter.incrementAndGet();
      assertNotNull(tr.get(DwcTerm.scientificName));
      assertEquals(tr.get(DwcaTerm.ID), tr.get(DwcTerm.taxonID));
    });
    assertEquals(9, counter.get());
  }

  /**
   * BDJ with 1 records only
   */
  @Test
  public void bdj() throws Exception {
    try (var dir = TempFile.directory()) {

      CompressionUtil.decompressFile(dir.file, Resources.toFile("dwca/bdj.archive"));
      DwcaReader reader = DwcaReader.from(dir.file.toPath());

      assertEquals(4, reader.size());
      assertEquals(DwcTerm.Taxon, reader.coreRowType());
      assertFalse(reader.coreSchema().isTsv());

      final AtomicInteger counter = new AtomicInteger(0);
      reader.stream(DwcTerm.Taxon).forEach(tr -> {
        counter.incrementAndGet();
        assertNotNull(tr.get(DwcTerm.scientificName));
        assertEquals(tr.get(DwcaTerm.ID), tr.get(DwcTerm.taxonID));
      });
      assertEquals(1, counter.get());
    }
  }

  @Test
  @Disabled @Ignore("local test only")
  public void fromFile() throws Exception {
    try (var dir = TempFile.directory();
         var zip = TempFile.file()
    ) {
      String url = "http://opendata.globalnames.org/dwca/170-arctos-2024-09-10.tar.gz";
      try (var hc = HttpClientBuilder.create().build()) {
        hc.execute(new HttpGet(url), resp -> {
          try (var in = resp.getEntity().getContent()) {
            java.nio.file.Files.copy(in, zip.file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
          }
          return null;
        });
      }
      CompressionUtil.decompressFile(dir.file, zip.file);

      DwcaReader reader = DwcaReader.from(dir.file.toPath());

      assertEquals(2, reader.size());
      assertEquals(DwcTerm.Taxon, reader.coreRowType());
      assertFalse(reader.coreSchema().isTsv());
    }
  }
}