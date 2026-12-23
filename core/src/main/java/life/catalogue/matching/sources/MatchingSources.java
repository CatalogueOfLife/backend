package life.catalogue.matching.sources;

import life.catalogue.api.jackson.ApiModule;
import life.catalogue.api.vocab.Environment;
import life.catalogue.api.vocab.ThreatStatus;
import life.catalogue.matching.mmap.SealedStringMap;

import java.io.File;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.util.*;

import javax.annotation.Nullable;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.type.TypeReference;

/**
 * The sources of a matching server, as {@link MatchingSourcesBuilder} wrote them: the ids of identifier sources with
 * the usages of the main dataset they are joined to, the IUCN categories of the main taxa and the environments of the
 * main usages. Memory mapped and read only. Without a sources directory there are none.
 */
public class MatchingSources implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(MatchingSources.class);
  public static final String DIR = "sources";
  static final String INFO_FILE = "sources.json";
  static final String ENVIRONMENTS_FILE = "environments.bin";
  private static final TypeReference<List<MatchingSourceInfo>> INFO_TYPE = new TypeReference<>() {};

  /**
   * How an id was resolved.
   */
  public enum Outcome {
    /**
     * No source recognises the id.
     */
    UNRECOGNISED,
    /**
     * The id is one of the main dataset, see {@link IdLookup#searchId()}.
     */
    MAIN,
    /**
     * The source recognises the id, but does not have it.
     */
    NOT_FOUND,
    /**
     * The source has the id several times.
     */
    NOT_UNIQUE,
    /**
     * The source has the id, but its usage is joined to no usage of the main dataset.
     */
    NOT_JOINED,
    FOUND
  }

  /**
   * @param source the source recognising the id, null if there is none
   * @param searchId the id as the source holds it
   * @param usage the usage of the source, if it has the id once
   */
  public record IdLookup(Outcome outcome, @Nullable MatchingSourceInfo source, @Nullable String searchId,
                         @Nullable SourceUsage usage) {}

  /**
   * @param sourceId the source's own id of the taxon, null if it has no status for it
   */
  public record IucnStatus(MatchingSourceInfo source, ThreatStatus status, @Nullable String sourceId) {}

  private final File dir;
  private final Arena arena;
  private final List<MatchingSourceInfo> infos;
  private final Map<Integer, SealedStringMap> ids = new HashMap<>();
  private final Map<Integer, SealedStringMap> iucn = new HashMap<>();
  @Nullable
  private final SealedStringMap environments;

  private MatchingSources(File dir) throws IOException {
    this.dir = dir;
    File info = new File(dir, INFO_FILE);
    if (!info.exists()) {
      arena = null;
      infos = List.of();
      environments = null;
      return;
    }
    infos = List.copyOf(ApiModule.MAPPER.readValue(info, INFO_TYPE));
    arena = Arena.ofShared();
    try {
      for (var i : infos) {
        if (i.source.isMain()) continue;
        if (i.source.isIdentifier()) {
          ids.put(i.clbDatasetKey, SealedStringMap.open(idsFile(dir, i.clbDatasetKey), arena));
        }
        if (i.source.isIucn()) {
          iucn.put(i.clbDatasetKey, SealedStringMap.open(iucnFile(dir, i.clbDatasetKey), arena));
        }
      }
      File env = new File(dir, ENVIRONMENTS_FILE);
      environments = env.exists() ? SealedStringMap.open(env, arena) : null;
    } catch (IOException | RuntimeException e) {
      arena.close();
      throw e;
    }
    LOG.info("Opened {} matching sources from {}", infos.size(), dir);
  }

  /**
   * @param dir the sources directory, see {@link #dir(File)}
   * @return the sources in it, none if the directory holds none
   */
  public static MatchingSources open(File dir) throws IOException {
    return new MatchingSources(dir);
  }

  /**
   * @param storageDir the matcher storage directory of the matching server
   */
  public static File dir(File storageDir) {
    return new File(storageDir, DIR);
  }

  static File idsFile(File dir, int key) {
    return new File(dir, "ids-" + key + ".bin");
  }

  static File iucnFile(File dir, int key) {
    return new File(dir, "iucn-" + key + ".bin");
  }

  static File infoFile(File dir) {
    return new File(dir, INFO_FILE);
  }

  static File environmentsFile(File dir) {
    return new File(dir, ENVIRONMENTS_FILE);
  }

  public List<MatchingSourceInfo> infos() {
    return infos;
  }

  /**
   * @return the main dataset, null without sources
   */
  @Nullable
  public MatchingSourceInfo main() {
    return infos.stream().filter(i -> i.source.isMain()).findFirst().orElse(null);
  }

  /**
   * @return the sources resolving ids, the main dataset not included
   */
  public List<MatchingSourceInfo> identifierSources() {
    return infos.stream().filter(i -> !i.source.isMain() && i.source.isIdentifier()).toList();
  }

  public List<MatchingSourceInfo> iucnSources() {
    return infos.stream().filter(i -> !i.source.isMain() && i.source.isIucn()).toList();
  }

  /**
   * @return the size of the files of a source
   */
  public long sizeInBytes(MatchingSourceInfo info) {
    if (info.source.isMain()) {
      File env = environmentsFile(dir);
      return env.exists() ? env.length() : 0;
    }
    long size = 0;
    for (File f : List.of(idsFile(dir, info.clbDatasetKey), iucnFile(dir, info.clbDatasetKey))) {
      if (f.exists()) {
        size += f.length();
      }
    }
    return size;
  }

  /**
   * Resolves an id by the first source that recognises it, the main dataset first, as matching-ws does.
   */
  public IdLookup lookup(@Nullable String id) {
    if (StringUtils.isBlank(id)) {
      return new IdLookup(Outcome.UNRECOGNISED, null, null, null);
    }
    var main = main();
    if (main != null) {
      var sid = main.source.idForSearch(id);
      if (sid.isPresent()) {
        return new IdLookup(Outcome.MAIN, main, sid.get(), null);
      }
    }
    for (var i : identifierSources()) {
      var sid = i.source.idForSearch(id);
      if (sid.isPresent()) {
        return lookup(i, sid.get());
      }
    }
    return new IdLookup(Outcome.UNRECOGNISED, null, null, null);
  }

  private IdLookup lookup(MatchingSourceInfo i, String searchId) {
    var values = ids.get(i.clbDatasetKey).get(searchId);
    if (values.isEmpty()) {
      return new IdLookup(Outcome.NOT_FOUND, i, searchId, null);
    }
    if (values.size() > 1) {
      return new IdLookup(Outcome.NOT_UNIQUE, i, searchId, null);
    }
    var u = SourceUsage.decode(searchId, values.getFirst());
    return new IdLookup(u.mainId() == null ? Outcome.NOT_JOINED : Outcome.FOUND, i, searchId, u);
  }

  /**
   * Looks the id up in every identifier source that recognises it, to check whether it is present and joined.
   * @return the usages found, joined or not
   */
  public List<IdLookup> lookupAll(@Nullable String id) {
    List<IdLookup> found = new ArrayList<>();
    if (StringUtils.isBlank(id)) {
      return found;
    }
    for (var i : identifierSources()) {
      var sid = i.source.idForSearch(id);
      if (sid.isPresent()) {
        var l = lookup(i, sid.get());
        if (l.outcome() == Outcome.FOUND || l.outcome() == Outcome.NOT_JOINED) {
          found.add(l);
        }
      }
    }
    return found;
  }

  /**
   * @param acceptedId a taxon of the main dataset
   * @return its IUCN category in each IUCN source, NOT_EVALUATED where a source has none
   */
  public List<IucnStatus> iucn(String acceptedId) {
    List<IucnStatus> st = new ArrayList<>();
    for (var i : iucnSources()) {
      String v = iucn.get(i.clbDatasetKey).getFirst(acceptedId);
      if (v == null) {
        st.add(new IucnStatus(i, ThreatStatus.NOT_EVALUATED, null));
      } else {
        String[] parts = StringUtils.splitPreserveAllTokens(v, '\t');
        st.add(new IucnStatus(i, ThreatStatus.valueOf(parts[0]), parts.length > 1 && !parts[1].isEmpty() ? parts[1] : null));
      }
    }
    return st;
  }

  /**
   * @return the environments of a usage of the main dataset
   */
  public Set<Environment> environments(String usageId) {
    if (environments == null) {
      return Set.of();
    }
    String v = environments.getFirst(usageId);
    if (v == null || v.isEmpty()) {
      return Set.of();
    }
    Set<Environment> envs = EnumSet.noneOf(Environment.class);
    for (String e : v.split(",")) {
      envs.add(Environment.valueOf(e));
    }
    return envs;
  }

  @Override
  public void close() {
    if (arena != null) {
      arena.close();
    }
  }
}
