package life.catalogue.matching.sources;

import life.catalogue.api.jackson.ApiModule;
import life.catalogue.api.model.*;
import life.catalogue.api.vocab.MatchType;
import life.catalogue.api.vocab.MatchingMode;
import life.catalogue.api.vocab.ThreatStatus;
import life.catalogue.dao.TreeStreams;
import life.catalogue.db.PgUtils;
import life.catalogue.db.mapper.DatasetMapper;
import life.catalogue.db.mapper.DistributionMapper;
import life.catalogue.db.mapper.NameUsageMapper;
import life.catalogue.interpreter.NameInterpreter;
import life.catalogue.matching.AbstractMatchingJob;
import life.catalogue.matching.MatchingUtils;
import life.catalogue.matching.UsageMatch;
import life.catalogue.matching.UsageMatcher;
import life.catalogue.matching.mmap.SealedStringMap;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import javax.annotation.Nullable;

import org.apache.commons.io.FileUtils;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.gbif.nameparser.api.Rank;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Builds the sources of a matching server while the database is still there, after its main matcher store:
 * every usage of a source dataset is matched in STRICT mode against the main matcher, as matching-ws joins its
 * identifier and ancillary indexes. Only a match to a single usage joins, never a higher rank one.
 * <ul>
 *   <li>An identifier source keeps all its ids, joined or not, with the main usage and its own name, rank and status.</li>
 *   <li>An IUCN source gives the IUCN category of its accepted taxa to the accepted main taxon they join, if both have
 *   the same name and rank. A taxon of the source with several categories is left out, as is a main taxon the source
 *   gives several categories.</li>
 *   <li>The main dataset gives the environments of its usages.</li>
 * </ul>
 * A source whose dataset does not exist is skipped.
 */
public class MatchingSourcesBuilder {
  private static final Logger LOG = LoggerFactory.getLogger(MatchingSourcesBuilder.class);
  private static final int BATCH = 1000;

  private final File dir;
  private final int mainKey;
  private final UsageMatcher main;
  private final SqlSessionFactory factory;
  private final int threads;
  private final MatchingUtils utils;
  private final NameInterpreter interpreter = new NameInterpreter(new DatasetSettings(), true);

  private MatchingSourcesBuilder(File dir, int mainKey, UsageMatcher main, SqlSessionFactory factory, int threads) {
    this.dir = dir;
    this.mainKey = mainKey;
    this.main = main;
    this.factory = factory;
    this.threads = Math.max(1, threads);
    this.utils = new MatchingUtils(main.getNameIndex());
  }

  /**
   * @param dir the sources directory to write, see {@link MatchingSources#dir(File)}
   * @param main the matcher of the main dataset, with the names index it was built with
   * @param threads the number of threads matching the names of a source
   * @return the sources written, without the ones whose dataset does not exist
   */
  public static List<MatchingSourceInfo> build(File dir, int mainKey, List<MatchingSource> sources, UsageMatcher main,
                                               SqlSessionFactory factory, int threads) throws Exception {
    FileUtils.forceMkdir(dir);
    var b = new MatchingSourcesBuilder(dir, mainKey, main, factory, threads);
    List<MatchingSourceInfo> infos = new ArrayList<>();
    for (var src : sources) {
      var info = b.build(src);
      if (info != null) {
        infos.add(info);
      }
    }
    ApiModule.MAPPER.writeValue(MatchingSources.infoFile(dir), infos);
    LOG.info("Built {} matching sources in {}", infos.size(), dir);
    return infos;
  }

  @Nullable
  private MatchingSourceInfo build(MatchingSource src) throws Exception {
    final int key = src.isMain() ? mainKey : src.key;
    Dataset d;
    try (SqlSession session = factory.openSession()) {
      d = session.getMapper(DatasetMapper.class).get(key);
    }
    if (d == null) {
      LOG.warn("Matching source {} does not exist, skip it", src);
      return null;
    }
    var info = new MatchingSourceInfo(src);
    info.clbDatasetKey = key;
    info.datasetKey = d.getGbifKey();
    info.datasetAlias = d.getAlias() != null ? d.getAlias() : src.alias;
    info.datasetTitle = d.getTitle();
    info.attempt = d.getAttempt();
    if (src.isMain()) {
      info.nameUsageCount = main.store().size();
      writeEnvironments();
    } else {
      if (src.isIucn() && d.getGbifKey() == null) {
        LOG.warn("IUCN source {} has no GBIF dataset key, GBIF pipelines will not recognise its status", src);
      }
      join(info);
    }
    LOG.info("Matching source {} {}: {} usages, {} joined to the main dataset, {} IUCN categories", key, info.datasetAlias,
      info.nameUsageCount, info.matchesToMain, info.iucnCount);
    return info;
  }

  private void writeEnvironments() throws IOException {
    try (var w = new SealedStringMap.Writer(dir); SqlSession session = factory.openSession()) {
      PgUtils.consume(() -> session.getMapper(NameUsageMapper.class).processEnvironments(mainKey), t ->
        w.put(t.getId(), t.getEnvironments().stream().map(Enum::name).sorted().collect(Collectors.joining(",")))
      );
      w.write(MatchingSources.environmentsFile(dir));
      LOG.info("Wrote the environments of {} usages of dataset {}", w.size(), mainKey);
    }
  }

  private void join(MatchingSourceInfo info) throws Exception {
    final MatchingSource src = info.source;
    final Map<String, ThreatStatus> threats = src.isIucn() ? threatStatus(info.clbDatasetKey) : Map.of();
    // IUCN category and source id by accepted main taxon
    final Map<String, Set<String>> iucn = new ConcurrentHashMap<>();
    final AtomicLong total = new AtomicLong();
    final AtomicLong joined = new AtomicLong();
    var exec = new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(threads * 2),
      new ThreadPoolExecutor.CallerRunsPolicy());
    List<Future<?>> futures = new ArrayList<>();
    try (var ids = src.isIdentifier() ? new SealedStringMap.Writer(dir) : null) {
      try (SqlSession session = factory.openSession();
           var usages = TreeStreams.dataset(session, TreeTraversalParameter.dataset(info.clbDatasetKey))
      ) {
        List<SimpleNameClassified<SimpleName>> batch = new ArrayList<>(BATCH);
        var iter = usages.iterator();
        while (iter.hasNext()) {
          batch.add(iter.next());
          if (batch.size() >= BATCH) {
            final var b = batch;
            futures.add(exec.submit(() -> b.forEach(sn -> join(sn, ids, threats, iucn, total, joined))));
            batch = new ArrayList<>(BATCH);
          }
        }
        final var b = batch;
        futures.add(exec.submit(() -> b.forEach(sn -> join(sn, ids, threats, iucn, total, joined))));
      }
      exec.shutdown();
      for (var f : futures) {
        f.get();
      }
      if (ids != null) {
        ids.write(MatchingSources.idsFile(dir, info.clbDatasetKey));
      }
    } finally {
      exec.shutdownNow();
    }
    info.nameUsageCount = total.get();
    info.matchesToMain = joined.get();
    if (src.isIucn()) {
      info.iucnCount = writeIucn(info.clbDatasetKey, iucn);
    }
  }

  private void join(SimpleNameClassified<SimpleName> sn, @Nullable SealedStringMap.Writer ids, Map<String, ThreatStatus> threats,
                    Map<String, Set<String>> iucn, AtomicLong total, AtomicLong joined) {
    total.incrementAndGet();
    UsageMatch m;
    try {
      m = AbstractMatchingJob.interpretAndMatch(query(sn), MatchingUtils.toSimpleNameCached(sn.getClassification()),
        new IssueContainer.Simple(), false, MatchingMode.STRICT, interpreter, utils, main);
    } catch (RuntimeException e) {
      LOG.info("Failed to match {} {} [{}]: {}", sn.getRank(), sn.getLabel(), sn.getId(), e.getMessage());
      m = null;
    }
    final boolean single = m != null && m.isMatch() && m.type != MatchType.HIGHERRANK;
    if (single) {
      joined.incrementAndGet();
    }
    if (ids != null) {
      ids.put(sn.getId(), new SourceUsage(sn.getId(), single ? m.usage.getId() : null, sn.getName(), sn.getAuthorship(),
        str(sn.getRank()), str(sn.getStatus()), sn.getParent()).encode());
    }
    var status = threats.get(sn.getId());
    if (single && status != null && sn.getStatus() != null && sn.getStatus().isTaxon()) {
      var acc = accepted(m.usage);
      // only taxa of the same name and rank, as matching-ws does
      if (acc != null && acc.getName() != null && acc.getName().equalsIgnoreCase(sn.getName()) && acc.getRank() == sn.getRank()) {
        iucn.computeIfAbsent(acc.getId(), k -> ConcurrentHashMap.newKeySet()).add(status.name() + "\t" + sn.getId());
      }
    }
  }

  /**
   * @return the source usage as it is matched: a rank of OTHER is no rank at all. UKSI ranks its microspecies,
   *         nothospecies, aggregates and lichens so, which would otherwise never join the species of the same name.
   */
  private static SimpleName query(SimpleName sn) {
    if (sn.getRank() == Rank.OTHER) {
      var q = new SimpleName(sn);
      q.setRank(null);
      return q;
    }
    return sn;
  }

  @Nullable
  private static SimpleName accepted(SimpleNameClassified<? extends SimpleName> u) {
    if (u.getStatus() != null && u.getStatus().isSynonym()) {
      var cl = u.getClassification();
      return cl == null || cl.isEmpty() ? null : cl.getFirst();
    }
    return u;
  }

  private Map<String, ThreatStatus> threatStatus(int datasetKey) {
    Map<String, ThreatStatus> threats = new HashMap<>();
    try (SqlSession session = factory.openSession()) {
      PgUtils.consume(() -> session.getMapper(DistributionMapper.class).processThreatStatus(datasetKey),
        ts -> threats.put(ts.getTaxonId(), ts.getStatus())
      );
    }
    LOG.info("Read {} threat categories of dataset {}", threats.size(), datasetKey);
    return threats;
  }

  /**
   * @return the number of main taxa with a category
   */
  private long writeIucn(int datasetKey, Map<String, Set<String>> iucn) throws IOException {
    long count = 0;
    try (var w = new SealedStringMap.Writer(dir)) {
      for (var e : iucn.entrySet()) {
        var categories = e.getValue().stream().map(v -> v.substring(0, v.indexOf('\t'))).collect(Collectors.toSet());
        if (categories.size() == 1) {
          // the lowest source id of the same category, so a rebuild gives the same one
          w.put(e.getKey(), e.getValue().stream().sorted().findFirst().orElseThrow());
          count++;
        } else {
          LOG.debug("Taxon {} has several IUCN categories in dataset {}: {}", e.getKey(), datasetKey, e.getValue());
        }
      }
      w.write(MatchingSources.iucnFile(dir, datasetKey));
    }
    return count;
  }

  @Nullable
  private static String str(@Nullable Enum<?> e) {
    return e == null ? null : e.name();
  }
}
