package life.catalogue.common.io;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import org.apache.commons.compress.archivers.ArchiveEntry;
import org.apache.commons.compress.archivers.ArchiveException;
import org.apache.commons.compress.archivers.ArchiveInputStream;
import org.apache.commons.compress.archivers.ArchiveStreamFactory;
import org.apache.commons.compress.archivers.zip.ParallelScatterZipCreator;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.apache.commons.compress.compressors.CompressorException;
import org.apache.commons.compress.parallel.FileBasedScatterGatherBackingStore;
import org.apache.commons.compress.parallel.ScatterGatherBackingStoreSupplier;
import org.apache.commons.compress.compressors.CompressorStreamFactory;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.io.IOUtils;
import org.apache.commons.io.filefilter.HiddenFileFilter;
import org.apache.commons.io.filefilter.TrueFileFilter;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.Lists;

public class CompressionUtil {
  
  private CompressionUtil() {
    throw new UnsupportedOperationException("Can't initialize class");
  }
  
  private static final Logger LOG = LoggerFactory.getLogger(CompressionUtil.class);
  private static final int BUFFER = 64 * 1024;
  private static final byte[] ZIP_ENTRY = {'P', 'K', 3, 4};
  private static final byte[] ZIP_END = {'P', 'K', 5, 6};
  // the end record of 22 bytes with the longest possible comment
  private static final int ZIP_END_MAX_LENGTH = 22 + 0xFFFF;

  /**
   * Decompresses a file trying zip, then gzip, tar and the like, regardless of the filename or its suffix.
   * A file that is neither compressed nor an archive is copied as it is.
   * A damaged archive - truncated, with entries failing their checksum - is an error, never extracted in part or taken as
   * an uncompressed file: an import would take whatever is missing as removed from the source.
   *
   * @param directory      directory where archive's contents will be decompressed to.
   *                       If already existing it will be wiped
   * @param compressedFile compressed file
   * @return list of files that have been extracted
   * @throws IOException if the archive is damaged, a problem occurred reading the compressed file or the directory couldn't
   *                     be written to
   */
  public static List<File> decompressFile(File directory, File compressedFile) throws IOException {
    if (directory.exists()) {
      LOG.debug("Remove existing uncompressed dir {}", directory.getAbsolutePath());
      FileUtils.deleteDirectory(directory);
    }
    directory.mkdirs();

    // first try zip. Only a failure to open it says that it might be sth else, one while extracting says it is damaged
    final ZipFile zf;
    try {
      zf = new ZipFile(compressedFile);
    } catch (ZipException e) {
      if (startsWith(compressedFile, ZIP_ENTRY)) {
        if (!endsWithZipDirectory(compressedFile)) {
          throw new ZipException("Truncated zip archive " + compressedFile.getName() + ", its central directory is missing");
        }
        // java is stricter than others, e.g. about entry names which are not in UTF8. It can still be read as a stream
        LOG.info("Zip archive {} cannot be opened, read it as a stream: {}", compressedFile, e.getMessage());
      }
      return unpackOther(directory, compressedFile);
    }
    try (zf) {
      return unzip(directory, zf);
    }
  }

  private static boolean startsWith(File file, byte[] signature) throws IOException {
    try (InputStream in = new FileInputStream(file)) {
      return Arrays.equals(signature, in.readNBytes(signature.length));
    }
  }

  /**
   * @return true if the record that ends every zip archive is found where it has to be, only followed by an optional comment
   */
  private static boolean endsWithZipDirectory(File file) throws IOException {
    try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
      final byte[] tail = new byte[(int) Math.min(raf.length(), ZIP_END_MAX_LENGTH)];
      raf.seek(raf.length() - tail.length);
      raf.readFully(tail);
      for (int i = tail.length - ZIP_END.length; i >= 0; i--) {
        if (Arrays.equals(ZIP_END, 0, ZIP_END.length, tail, i, i + ZIP_END.length)) {
          return true;
        }
      }
      return false;
    }
  }

  /**
   * Uses apache to decompress any archive and preserve subdirectories, but remove hidden files and directories
   */
  public static List<File> unpackOther(File directory, File zipFile) throws IOException {
    List<File> files = new ArrayList<>();
    try (var fin = new BufferedInputStream(new FileInputStream(zipFile))) {
      try (var in = new CompressorStreamFactory().createCompressorInputStream(fin)) {
        files = unarchive(directory, in, zipFile.getName());
      } catch (CompressorException e) {
        // tar only?
        files = unarchive(directory, fin, zipFile.getName());
      }
    }
    return files;
  }

  private static List<File> unarchive(File directory, InputStream stream, String originalFilename) throws IOException {
    // detecting the archive format reads ahead and resets this stream, but not the one it buffers.
    // So it is the only one with the complete content of a single file
    final InputStream in = new BufferedInputStream(stream);
    try (ArchiveInputStream ain = new ArchiveStreamFactory().createArchiveInputStream(in)) {
      ArchiveEntry entry;
      while ((entry = ain.getNextEntry()) != null) {
        // ignore hidden directories
        if (entry.isDirectory()) {
          if (isHiddenFile(new File(entry.getName()))) {
            LOG.debug("Ignoring hidden directory: {}", entry.getName());
          } else {
            new File(directory, entry.getName()).mkdir();
          }
        }
        // ignore hidden files
        else {
          if (isHiddenFile(new File(entry.getName()))) {
            LOG.debug("Ignoring hidden file: {}", entry.getName());
          } else {
            File targetFile = new File(directory, entry.getName());
            // ensure parent folder always exists, and extract file
            targetFile.getParentFile().mkdirs();
            LOG.debug("Extracting file: {} to: {}", entry.getName(), targetFile.getAbsolutePath());
            try (FileOutputStream out = new FileOutputStream(targetFile)) {
              IOUtils.copy(ain, out);
            }
          }
        }
      }
      // remove the wrapping root directory and flatten structure
      removeRootDirectories(directory);
      return listFiles(directory);

    } catch (ArchiveException e) {
      // single, compressed file
      File targetFile = new File(directory, FilenameUtils.getBaseName(originalFilename));
      LOG.info("No archive. Using single file: {} ", targetFile.getAbsolutePath());
      try (FileOutputStream out = new FileOutputStream(targetFile)) {
        IOUtils.copy(in, out);
      }
      return List.of(targetFile);
    }
  }

  static List<File> listFiles(File root) throws IOException {
    var rootPath = root.toPath();
    try (var paths = Files.walk(rootPath)) {
      return paths
        .filter(p -> !p.equals(rootPath))
        .map(Path::toFile)
        .collect(Collectors.toList());
    }
  }

  /**
   * Zip a directory with all files but skipping included subdirectories.
   * Only files directly within the directory are added to the archive.
   *
   * @param dir     the directory to zip
   * @param zipFile the zipped file
   */
  public static void zipDir(File dir, File zipFile) throws IOException {
    zipDir(dir, zipFile, false);
  }
  
  /**
   * Zip a directory with all files. Files in Subdirectories will be included if the inclSubdirs is true.
   *
   * @param dir         the directory to zip
   * @param zipFile     the zipped file
   * @param inclSubdirs if true includes all subdirectories recursively
   */
  public static void zipDir(File dir, File zipFile, boolean inclSubdirs) throws IOException {
    Collection<File> files = org.apache.commons.io.FileUtils.listFiles(dir, null, inclSubdirs);
    zipFiles(files, dir, zipFile);
  }
  
  /**
   * Zips a directory, deflating the entries on several threads at once. Deflating a multi GB export archive
   * is otherwise a long single threaded tail on a job that is already done.
   *
   * Note that the entries come out in completion order rather than directory order. Both zip readers and the
   * DwC-A/ColDP formats address files by name, so this only changes the archive's internal layout.
   *
   * @param level   java.util.zip.Deflater level, -1 for the default
   * @param threads deflating threads; 1 or less keeps the single threaded writer
   */
  public static void zipDir(File dir, File zipFile, boolean inclSubdirs, int level, int threads) throws IOException {
    Collection<File> files = org.apache.commons.io.FileUtils.listFiles(dir, null, inclSubdirs);
    if (threads <= 1 || files.size() < 2) {
      zipFiles(files, dir, zipFile, level);
    } else {
      zipFilesParallel(files, dir, zipFile, level, threads);
    }
  }

  private static void zipFilesParallel(Collection<File> files, File rootContext, File zipFile, int level, int threads) throws IOException {
    LOG.info("Zip {} files into {} with {} threads at level {}", files.size(), zipFile, threads, level);
    // the scatter store holds the deflated bytes until they are assembled, so it needs room next to the archive
    final File scatterDir = zipFile.getParentFile();
    final ExecutorService exec = Executors.newFixedThreadPool(threads);
    final ScatterGatherBackingStoreSupplier supplier = () -> new FileBasedScatterGatherBackingStore(
      File.createTempFile("clb-zip-", ".tmp", scatterDir));
    final ParallelScatterZipCreator creator = new ParallelScatterZipCreator(exec, supplier, level);

    for (File f : files) {
      String zipPath = StringUtils.removeStart(f.getAbsolutePath(), rootContext.getAbsolutePath() + File.separator);
      ZipArchiveEntry entry = new ZipArchiveEntry(zipPath);
      entry.setMethod(ZipEntry.DEFLATED);
      entry.setSize(f.length());
      creator.addArchiveEntry(entry, () -> {
        try {
          return new BufferedInputStream(new FileInputStream(f), BUFFER);
        } catch (FileNotFoundException e) {
          throw new UncheckedIOException(e);
        }
      });
    }

    try (ZipArchiveOutputStream out = new ZipArchiveOutputStream(zipFile)) {
      creator.writeTo(out);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted while zipping " + zipFile, e);
    } catch (ExecutionException e) {
      throw new IOException("Failed to zip " + zipFile, e);
    } finally {
      exec.shutdownNow();
    }
  }

  public static void zipFile(File file, File zipFile) throws IOException {
    zipFiles(Set.of(file), file.getParentFile(), zipFile);
  }
  
  /**
   * Creates a zip archive from a given collection of files.
   * In order to preserve paths in the archive a rootContext can be specified which will be removed from the individual
   * zip entries. For example a rootContext of /home/freak with a file /home/freak/photo/birthday.jpg to be zipped
   * will result in a zip entry with a path photo/birthday.jpg.
   *
   * @param files       to be included in the zip archive
   * @param rootContext optional path to be removed from each file
   * @param zipFile     the zip file to be created
   * @throws IOException
   */
  public static void zipFiles(Collection<File> files, File rootContext, File zipFile) throws IOException {
    zipFiles(files, rootContext, zipFile, Deflater.DEFAULT_COMPRESSION);
  }

  /**
   * @param level java.util.zip.Deflater level, -1 for the default. Lower levels trade a somewhat larger
   *              archive for a lot less CPU, which is worth it on a multi GB export.
   */
  public static void zipFiles(Collection<File> files, File rootContext, File zipFile, int level) throws IOException {
    if (files.isEmpty()) {
      LOG.info("no files to zip.");
    } else {
      try (
        FileOutputStream dest = new FileOutputStream(zipFile);
        ZipOutputStream out = new ZipOutputStream(new BufferedOutputStream(dest, BUFFER));
      ) {
        out.setLevel(level);
        byte[] data = new byte[BUFFER];
        for (File f : files) {
          LOG.debug("Adding file {} to archive", f);
          try (FileInputStream fi = new FileInputStream(f);
               BufferedInputStream origin = new BufferedInputStream(fi, BUFFER)
          ) {
            String zipPath = StringUtils.removeStart(f.getAbsolutePath(), rootContext.getAbsolutePath() + File.separator);
            ZipEntry entry = new ZipEntry(zipPath);
            out.putNextEntry(entry);
            int count;
            while ((count = origin.read(data, 0, BUFFER)) != -1) {
              out.write(data, 0, count);
            }
          }
        }
        out.finish();
      } catch (IOException e) {
        LOG.error("IOException while zipping files: {}", files);
        throw e;
      }
    }
  }
  
  /**
   * Extracts a zipped file into a target directory. If the file is wrapped in a root directory, this is removed by
   * default. Other subdirectories, unless hidden, are kept.
   * </br>
   * The following types of files are also ignored by default:
   * i) hidden files (i.e. files starting with a dot)
   * ii) Apple resource fork (__MACOSX), including its subdirectories and subfiles
   *
   * @param directory where the zipped file and its subdirectories should be extracted to
   * @param zipFile   to extract
   * @return a list of all created files and directories extracted to target directory
   */
  public static List<File> unzipFile(File directory, File zipFile) throws IOException {
    try (ZipFile zf = new ZipFile(zipFile)) {
      return unzip(directory, zf);
    }
  }

  private static List<File> unzip(File directory, ZipFile zf) throws IOException {
    LOG.debug("Unzipping archive {} into directory: {}", zf.getName(), directory.getAbsolutePath());
    Enumeration<? extends ZipEntry> entries = zf.entries();
    while (entries.hasMoreElements()) {
      ZipEntry entry = entries.nextElement();
      // ignore hidden directories
      if (entry.isDirectory()) {
        if (isHiddenFile(new File(entry.getName()))) {
          LOG.debug("Ignoring hidden directory: {}", entry.getName());
        } else {
          new File(directory, entry.getName()).mkdir();
        }
      }
      // ignore hidden files
      else {
        if (isHiddenFile(new File(entry.getName()))) {
          LOG.debug("Ignoring hidden file: {}", entry.getName());
        } else {
          File targetFile = new File(directory, entry.getName());
          // ensure parent folder always exists, and extract file
          targetFile.getParentFile().mkdirs();
          extractFile(zf, entry, targetFile);
        }
      }
    }
    // remove the wrapping root directory and flatten structure
    removeRootDirectories(directory);
    return listFiles(directory);
  }
  
  /**
   * @return true if file is a hidden file or directory, or if any of its parent directories are hidden checking
   * recursively
   */
  private static boolean isHiddenFile(File f) {
    if (f.getName().startsWith(".")) {
      return true;
    } else if (f.getParentFile() != null) {
      return isHiddenFile(f.getParentFile());
    }
    return false;
  }
  
  /**
   * Removes a wrapping root directory and flatten its structure by moving all that root directory's files and
   * subdirectories up to the same level as the root directory.
   */
  private static void removeRootDirectories(File directory) {
    File[] rootFiles = directory.listFiles((FileFilter) HiddenFileFilter.VISIBLE);
    if (rootFiles != null && rootFiles.length == 1) {
      File root = rootFiles[0];
      if (root.isDirectory()) {
        LOG.debug("Removing single root folder {} found in decompressed archive", root.getAbsoluteFile());
        final Path rootPath = root.toPath();
        final Path dirPath = directory.toPath();
        for (File f : org.apache.commons.io.FileUtils.listFilesAndDirs(root, TrueFileFilter.TRUE, TrueFileFilter.TRUE)) {
          if (!f.equals(root)) {
            // resolve the path relative to the root, the root path used to be taken as a regex
            File f2 = dirPath.resolve(rootPath.relativize(f.toPath())).toFile();
            f.renameTo(f2);
          }
        }
        root.delete();
      }
    }
  }
  
  /**
   * Extract an entry from a zipped file into a target file.
   *
   * @param zf         .zip file being unzipped (ZipFile)
   * @param entry      entry in .zip file currently being examined (ZipEntry)
   * @param targetFile destination file to extract to
   * @throws IOException if the entry cannot be read or written completely or does not match its size and checksum,
   *                     which ZipFile does not verify
   */
  private static void extractFile(ZipFile zf, ZipEntry entry, File targetFile) throws IOException {
    LOG.debug("Extracting file: {} to: {}", entry.getName(), targetFile.getAbsolutePath());
    final CRC32 crc = new CRC32();
    final long size;
    try (InputStream in = new CheckedInputStream(zf.getInputStream(entry), crc);
         OutputStream out = new FileOutputStream(targetFile)
    ) {
      size = IOUtils.copyLarge(in, out, new byte[BUFFER]);
    }
    if (entry.getSize() >= 0 && entry.getSize() != size) {
      throw new ZipException("Damaged zip archive " + zf.getName() + ": " + entry.getName() + " has " + size + " bytes instead of " + entry.getSize());
    }
    if (entry.getCrc() >= 0 && entry.getCrc() != crc.getValue()) {
      throw new ZipException("Damaged zip archive " + zf.getName() + ": " + entry.getName() + " does not match its checksum");
    }
  }

}
