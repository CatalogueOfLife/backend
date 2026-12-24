package life.catalogue.csv;

import life.catalogue.common.io.PathUtils;
import life.catalogue.common.io.Resources;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class ExcelCsvExtractorTest {

  @Test
  public void extract() throws IOException {
    InputStream in = Resources.stream("xls/Pterophoroidea.xlsx");
    //InputStream in = new FileInputStream("/Users/markus/Downloads/legumes.xlsx");
    Path tempDir = Files.createTempDirectory("col");
    List<File> exports = ExcelCsvExtractor.extract(in, tempDir.toFile());
    assertEquals(9, exports.size());
  }

  /**
   * The names of sheets come from the file and must not lead out of the export folder.
   */
  @Test
  public void sheetNames() throws IOException {
    Path parent = Files.createTempDirectory("col-sheets");
    try {
      Path dir = Files.createDirectories(parent.resolve("export"));
      byte[] xls = workbook("Taxon", "../outside");
      List<File> exports = ExcelCsvExtractor.extract(new ByteArrayInputStream(xls), dir.toFile());
      assertEquals(List.of("Taxon.tsv", ".._outside.tsv"), exports.stream().map(File::getName).collect(Collectors.toList()));
      for (File f : exports) {
        assertEquals(dir.toFile(), f.getParentFile());
        assertEquals("ID\n1\n", Files.readString(f.toPath()));
      }
      try (var files = Files.list(parent)) {
        assertEquals(List.of(dir), files.collect(Collectors.toList()));
      }
    } finally {
      PathUtils.deleteRecursively(parent);
    }
  }

  /**
   * POI refuses to create sheets with such names, but it does read them.
   */
  private static byte[] workbook(String... sheets) throws IOException {
    var out = new ByteArrayOutputStream();
    try (var wb = new XSSFWorkbook()) {
      for (String name : sheets) {
        var sheet = wb.createSheet();
        sheet.createRow(0).createCell(0).setCellValue("ID");
        sheet.createRow(1).createCell(0).setCellValue("1");
        wb.getCTWorkbook().getSheets().getSheetArray(wb.getSheetIndex(sheet)).setName(name);
      }
      wb.write(out);
    }
    return out.toByteArray();
  }
}
