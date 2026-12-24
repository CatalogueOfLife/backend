package life.catalogue.release;

import life.catalogue.api.exception.NotFoundException;
import life.catalogue.api.model.*;
import life.catalogue.api.search.SectorSearchRequest;
import life.catalogue.api.vocab.*;
import life.catalogue.assembly.BaseSourceBareNames;
import life.catalogue.assembly.SectorSync;
import life.catalogue.assembly.SyncException;
import life.catalogue.assembly.SyncFactory;
import life.catalogue.assembly.TreeMergeHandlerConfig;
import life.catalogue.basgroup.HomotypicConsolidator;
import life.catalogue.basgroup.NameRelationCleaner;
import life.catalogue.basgroup.SectorPriority;
import life.catalogue.common.date.DateUtils;
import life.catalogue.common.text.CitationUtils;
import life.catalogue.common.io.UTF8IoUtils;
import life.catalogue.concurrent.DatasetLock;
import life.catalogue.concurrent.ExecutorUtils;
import life.catalogue.config.ReleaseConfig;
import life.catalogue.dao.*;
import life.catalogue.db.CopyDataset;
import life.catalogue.db.PgUtils;
import life.catalogue.db.mapper.*;
import life.catalogue.es.indexing.NameUsageIndexService;
import life.catalogue.exporter.ExportManager;
import life.catalogue.img.ImageService;
import life.catalogue.matching.*;
import life.catalogue.matching.nidx.NameIndex;

import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.Rank;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import javax.annotation.Nullable;

import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;

import jakarta.validation.Validator;

public class XRelease extends ProjectRelease {
  private static final Logger LOG = LoggerFactory.getLogger(XRelease.class);
  private final int baseReleaseKey;
  private final SectorImportDao siDao;
  // sectors as in the release with target pointing to the release usage identifiers
  private List<Sector> sectors;
  private static final String CYCLE_PARENT_ID = "cycleParentPlaceholder";
  private DSID<Integer> sectorProjectKey;
  private final User fullUser = new User();
  private final SyncFactory syncFactory;
  private final UsageMatcherFactory matcherFactory;
  private final NameIndex ni;
  private UsageMatcher matcher;
  private XReleaseConfig xCfg;
  private TreeMergeHandlerConfig mergeCfg;
  private XIdProvider usageIdGen;
  // merge sectors that did not make it into the release, see getFailedSectors()
  private final List<FailedSector> failedSectors = new ArrayList<>();
  // source datasets we hold a shared lock on while merging them
  private final Set<Integer> lockedSources = new HashSet<>();
  private int tmpProjectKey;
  // distinct source datasets of the base release and of the merge sectors, only known once all sectors are merged
  private int baseSourceCount;
  private int mergeSourceCount;

  /**
   * A merge sector that did not make it into the release and why. A failed sector does not fail the release, so this is
   * how it gets noticed: the job params, failed-sectors.tsv in the release report, the release notes and the email.
   */
  public record FailedSector(int sectorKey, int subjectDatasetKey, String reason) {
    @Override
    public String toString() {
      return "sector " + sectorKey + " of dataset " + subjectDatasetKey + ": " + reason;
    }
  }

  /**
   * The params of a release plus the merge sectors that failed.
   */
  public record XReleaseParams(int projectKey, Integer baseReleaseKey, Integer newDatasetKey, List<FailedSector> failedSectors) {
  }

  XRelease(SqlSessionFactory factory, SyncFactory syncFactory, UsageMatcherFactory matcherFactory, NameIndex nidx, NameUsageIndexService indexService, ImageService imageService,
           DatasetDao dDao, DatasetImportDao diDao, SectorImportDao siDao, ReferenceDao rDao, NameDao nDao, SectorDao sDao,
           int baseReleaseKey, int userKey, ReleaseConfig cfg, URI apiURI, URI clbURI, CloseableHttpClient client, Validator validator
  ) {
    super("releasing extended", factory, indexService, imageService, diDao, dDao, rDao, nDao, sDao, baseReleaseKey, userKey, cfg, apiURI, clbURI, client, validator);
    this.siDao = siDao;
    this.syncFactory = syncFactory;
    this.matcherFactory = matcherFactory;
    this.ni = nidx;
    this.baseReleaseKey = baseReleaseKey;
    fullUser.setKey(userKey);
    sectorProjectKey = DSID.root(projectKey);
    LOG.info("Build extended release for project {} from public release {}", projectKey, this.baseReleaseKey);
  }

  @Override
  public Object getParams() {
    var p = (CopyParams) super.getParams();
    return new XReleaseParams(p.projectKey(), p.baseReleaseKey(), p.newDatasetKey(), List.copyOf(failedSectors));
  }

  @VisibleForTesting
  void setCfg(XReleaseConfig xCfg) {
    this.xCfg = xCfg;
  }

  @Override
  protected void loadConfigs() {
    prCfg = loadConfig(XReleaseConfig.class, settings.getURI(Setting.XRELEASE_CONFIG), true);
    verifyConfigTemplates();
    xCfg = (XReleaseConfig) prCfg;
  }

  @Override
  protected void modifyDataset(Dataset d) {
    super.modifyDataset(d);
    d.setOrigin(DatasetOrigin.XRELEASE);
  }

  public static class XReleaseWrapper extends CitationUtils.ReleaseWrapper {
    final int baseSources;
    final int mergeSources;

    public XReleaseWrapper(CitationUtils.ReleaseWrapper data, int baseSources, int mergeSources) {
      super(data);
      this.baseSources = baseSources;
      this.mergeSources = mergeSources;
    }

    public int getBaseSources() {
      return baseSources;
    }

    public int getMergeSources() {
      return mergeSources;
    }

    public int getAllSources() {
      return baseSources + mergeSources;
    }
  }

  @Override
  protected CitationUtils.ReleaseWrapper metadataTemplateData(CitationUtils.ReleaseWrapper data) {
    // we only know the real numbers once all sectors are merged, see updateMetadata().
    // The description is rendered again after that - the rest of the metadata should not use the source number variables !!!
    return new XReleaseWrapper(data, baseSourceCount, mergeSourceCount);
  }

  @Override
  void initJob() throws Exception {
    // this creates the newDatasetKey - our final destination
    super.initJob();
    // we do copy the base release into a new tmp dataset that we merge into
    // and finally copy all data over to map the stable ids - just like we do with regular releases
    Dataset d = new Dataset();
    d.setTitle("Merge Project " + newDatasetKey);
    d.setOrigin(DatasetOrigin.XRELEASE);
    d.setSourceKey(projectKey);
    d.setPrivat(true);
    d.setType(newDataset.getType());
    d.setLicense(newDataset.getLicense());
    tmpProjectKey = dDao.createTemp(d, user);
    idMapDatasetKey = tmpProjectKey;

    // create sequences
    try (SqlSession session = factory.openSession(true)) {
      session.getMapper(DatasetPartitionMapper.class).createSequences(tmpProjectKey);
    }
    createIdMapTables();

    // create matcher against temp - this has no data yet, so we need to load the matcher once more after copying the base!
    this.matcher = matcherFactory.memory(tmpProjectKey);
    LOG.info("Created temporary project {} which will cleanup by itself in a few days", tmpProjectKey);
  }

  /**
   * Also deletes the temporary project. During prepWork that is what newDatasetKey points at, so it used to be the only
   * dataset deleted, and the empty release was left behind as the latest private release of the project.
   */
  @Override
  protected void deleteFailedRemains() {
    super.deleteFailedRemains();
    if (tmpProjectKey != 0) {
      deleteFailed(tmpProjectKey);
    }
  }

  @Override
  void prepWork() throws Exception {
    // fail early if components are not ready
    syncFactory.assertComponentsOnline();
    // ... or licenses of existing sectors are not compatible
    licenseCheck();

    // make sure the base release is fully matched
    // runs in parallel to the rest of the prep phase below
    Runnable matchMissingTask = new RematchMissing(factory, ni, null, baseReleaseKey, getUserKey());
    final var thread = ExecutorUtils.runInNewThread(matchMissingTask);
    try {
      // add new publisher sectors
      updatePublisherSectors();

      // load all merge sectors from project as they do not exist in the base release
      loadMergeSectors();

      // make sure the missing matching is completed before we deal with the real data
      thread.join();

    } finally {
      if (thread.isAlive()) {
        // the release failed or was cancelled before the rematch finished: nothing waits for it anymore,
        // so it must not carry on writing to the db on its own
        LOG.warn("Stop rematching base release {} as the release ended early", baseReleaseKey);
        thread.interrupt();
      }
    }

    // copy base release to tmp project - we keep all identifiers
    final int xreleaseDatasetKey = newDatasetKey;
    newDatasetKey = tmpProjectKey;
    copyData();

    // TEMPORARY: the base release has no unavailable bare names yet, read them from its sources
    copyBaseSourceBareNames();

    // prepare configs, create incertae sedis
    mergeCfg = new TreeMergeHandlerConfig(factory, xCfg, newDatasetKey, user);

    // load matcher
    this.matcher.store().load(factory);

    // prev release of the same origin. Resolved before the ids are mapped: the id provider needs it to keep name ids
    // sticky, and newDatasetKey points at the temp project from here until the final copy
    // The base release before ours tells the id reports which deletions the base release made, not this one
    final Integer prevBaseReleaseKey;
    try (SqlSession session = factory.openSession(true)) {
      var dm = session.getMapper(DatasetMapper.class);
      prevReleaseKey = dm.previousRelease(xreleaseDatasetKey);
      prevBaseReleaseKey = dm.previousRelease(baseReleaseKey);
    }

    // setup id generator
    usageIdGen = new XIdProvider(projectKey, tmpProjectKey, attempt, xreleaseDatasetKey, cfg, prCfg, factory);
    usageIdGen.setPrevReleaseKey(prevReleaseKey);
    usageIdGen.setPrevBaseReleaseKey(prevBaseReleaseKey);
    usageIdGen.removeIdsFromDataset(tmpProjectKey);

    mergeSectors();

    // sanitize merges
    homotypicGrouping();

    // flagging
    validateAndCleanTree();
    cleanImplicitTaxa();
    flagLoops();

    // remove orphan names and references
    removeOrphans(tmpProjectKey);

    // stable ids
    mapTmpIDs();

    // switch back to final release for the main copy phase
    newDatasetKey = xreleaseDatasetKey;

    // update metadata
    updateMetadata();
  }

  @Override
  protected void metrics() throws InterruptedException {
    // create sector metrics
    buildSectorMetrics();
    // main metrics
    super.metrics();
  }

  /**
   * The temporary project has been validated in prepWork already, see validateAndCleanTree().
   */
  @Override
  protected void validateRelease() {
    // nothing to do
  }

  @Override
  void finalWork() throws Exception {
    super.finalWork();
    // finally report about IDs which access names from the final release dataset
    checkIfCancelled();
    var start = LocalDateTime.now();
    usageIdGen.report();
    DateUtils.logDuration(LOG, "ID reporting", start);
    // drop tmp project sequences
    try (SqlSession session = factory.openSession(true)) {
      session.getMapper(DatasetPartitionMapper.class).deleteSequences(tmpProjectKey);
    }
  }

  private void licenseCheck() {
    final License projectLicense = dataset.getLicense();
    LOG.info("Checking source licenses against project license {} ...", projectLicense);
    try (SqlSession session = factory.openSession(true)) {
      var dm = session.getMapper(DatasetMapper.class);
      var sm = session.getMapper(SectorMapper.class);
      Set<Integer> sourceKeys = new HashSet<>();
      for (var s : sm.listByPriority(projectKey, Sector.Mode.MERGE)) {
        if (!sourceKeys.contains(s.getSubjectDatasetKey())) {
          Dataset src = dm.get(s.getSubjectDatasetKey());
          if (!License.isCompatible(src.getLicense(), projectLicense)) {
            LOG.warn("License {} of project {} is not compatible with license {} of source {}: {}", projectLicense, projectKey, src.getLicense(), src.getKey(), src.getTitle());
            throw new IllegalArgumentException("Source license " +src.getLicense()+ " of " + s + " is not compatible with license " +projectLicense+ " of project " + projectKey);
          }
          sourceKeys.add(s.getSubjectDatasetKey());
        }
      }
    }
  }

  private void updatePublisherSectors() {
    LOG.info("Updating publisher sectors");
    try (SqlSession session = factory.openSession(true)) {
      var pm = session.getMapper(SectorPublisherMapper.class);
      var publisher = pm.listAll(projectKey);
      // create missing sectors in project from publishers for compatible licenses only
      for (var p : publisher) {
        int newSectors = sDao.createMissingMergeSectorsFromPublisher(projectKey, fullUser.getKey(), p.getId(), xCfg.sourceDatasetExclusion);
        LOG.info("Created {} newly published merge sectors in project {} from publisher {} {}", newSectors, projectKey, p.getAlias(), p.getId());
      }
    }
  }

  private void loadMergeSectors() {
    // note that target taxa still refer to temp identifiers used in the project, not the stable ids from the base release
    try (SqlSession session = factory.openSession(true)) {
      SectorMapper sm = session.getMapper(SectorMapper.class);
      sectors = sm.listByPriority(projectKey, Sector.Mode.MERGE);
      // make sure dataset still exists for MERGE sectors
      var iter = sectors.iterator();
      while(iter.hasNext()){
        var s = iter.next();
        var src = DatasetInfoCache.CACHE.info(s.getSubjectDatasetKey(), true);
        if (src.deleted) {
          // remove sector
          LOG.warn("Removed merge sector {} as underlying dataset {} was deleted", s, src.key);
          sm.delete(s);
          iter.remove();
        }
        // move sector to release
        // we don't persist the sectors yet - this happens when we sync them in mergeSectors()
        s.setDatasetKey(tmpProjectKey);
      }
    }
  }

  private void moveSynonymChains(String phase) {
    int iterations = 0;
    try (SqlSession session = factory.openSession(true)) {
      int cnt = 1;
      while (cnt > 0 && iterations++ < 10) {
        cnt = session.getMapper(NameUsageMapper.class).moveSynonymOfSynonym(newDatasetKey);
        LOG.info("Moved {} synonyms of synonyms to their parent during phase {}", cnt, phase);
      }
    }
  }

  protected void homotypicGrouping() throws InterruptedException {
    checkIfCancelled();
    // drop relations of the sources that contradict their names or each other, the grouping relies on them
    new NameRelationCleaner(factory, newDatasetKey).clean();
    // detect and group basionyms
    final var prios = new SectorPriority(getDatasetKey(), factory);
    if (xCfg.homotypicConsolidation) {
      final LocalDateTime start = LocalDateTime.now();
      var hc = HomotypicConsolidator.entireDataset(factory, newDatasetKey, prios::priority);
      if (xCfg.basionymExclusions != null) {
        hc.setBasionymExclusions(xCfg.basionymExclusions);
      }
      if (xCfg.misspellingConsolidation) {
        hc.consolidateMisspellings();
      }
      hc.consolidate(xCfg.homotypicConsolidationThreads, getKey());
      DateUtils.logDuration(LOG, hc.getClass(), start);

    } else {
      LOG.warn("Homotypic grouping disabled in xrelease configs");
    }

    // finally flag duplicates with different authors as provisional
    if (xCfg.flagDuplicatesAsProvisional) {
      flagDuplicatesAsProvisional(prios);
    }
    // make sure we dont have synonym chains - sth we should really prevent in homotypic grouping itself!
    moveSynonymChains("post homotypic grouping");
    // a name that is a synonym of several accepted names now is an ambiguous synonym
    checkIfCancelled();
    new AmbiguousSynonymMarker(factory, newDatasetKey, user).mark();
  }

  private void updateMetadata() throws InterruptedException {
    checkIfCancelled();
    // update description
    if (prCfg.metadata.description != null) {
      final Set<Integer> baseSources = new HashSet<>();
      try (SqlSession session = factory.openSession(true)) {
        SectorMapper sm = session.getMapper(SectorMapper.class);
        SectorSearchRequest req = new SectorSearchRequest();
        req.setMode(Set.of(Sector.Mode.ATTACH, Sector.Mode.UNION));
        req.setDatasetKey(baseReleaseKey);
        PgUtils.consume(()->sm.processSearch(req), s -> {
          baseSources.add(s.getSubjectDatasetKey());
        });
      }
      // the description itself is rendered once the metrics exist, see ProjectRelease.postMetrics()
      baseSourceCount = baseSources.size();
      mergeSourceCount = (int) sectors.stream().map(Sector::getSubjectDatasetKey).distinct().count();
    }

    newDataset.appendNotes(String.format("Base release %s.", baseReleaseKey));
    if (!failedSectors.isEmpty()) {
      newDataset.appendNotes(String.format("%s merge sectors failed and are missing: %s.", failedSectors.size(),
        failedSectors.stream().map(fs -> fs.sectorKey() + " (dataset " + fs.subjectDatasetKey() + ")").collect(Collectors.joining(", "))
      ));
    }
    try (SqlSession session = factory.openSession(true)) {
      session.getMapper(DatasetMapper.class).update(newDataset);
    }
  }

  /**
   * flag loops, synonyms pointing to synonyms and nonexisting parents
   */
  protected void flagLoops() throws InterruptedException {
    checkIfCancelled();
    // any chained synonyms?
    try (SqlSession session = factory.openSession(false)) {
      var adder = new IssueAdder(tmpProjectKey, session);
      var chains = session.getMapper(NameUsageMapper.class).detectChainedSynonyms(newDatasetKey);
      if (chains != null && !chains.isEmpty()) {
        LOG.error("{} chained synonyms found in XRelease {}", chains.size(), newDatasetKey);

        var num = session.getMapper(NameUsageMapper.class);
        var key = DSID.<String>root(tmpProjectKey);

        for (var id : chains) {
          num.updateParentId(key.id(id), acceptedAncestorOrIncertae(num, id), user);
          adder.addIssue(id, Issue.CHAINED_SYNONYM);
          session.commit();
        }
      }
      // any accepted names below synonyms? Move to accepted
      var synParents = session.getMapper(NameUsageMapper.class).detectParentSynonyms(newDatasetKey);
      if (synParents != null && !synParents.isEmpty()) {
        LOG.error("{} taxa found in XRelease {} with synonyms as their parent", synParents.size(),newDatasetKey);
        var num = session.getMapper(NameUsageMapper.class);
        var key = DSID.<String>root(tmpProjectKey);
        for (var id : synParents) {
          num.updateParentId(key.id(id), acceptedAncestorOrIncertae(num, id), user);
          adder.addIssue(id, Issue.SYNONYM_PARENT);
          session.commit();
        }
      }

      // cut potential cycles in the tree?
      var cycles = session.getMapper(NameUsageMapper.class).detectLoop(newDatasetKey);
      if (cycles != null && !cycles.isEmpty()) {
        LOG.error("{} cycles found in the parent-child classification of dataset {}", cycles.size(), newDatasetKey);
        var tm = session.getMapper(TaxonMapper.class);
        var num = session.getMapper(NameUsageMapper.class);

        Name n = Name.newBuilder()
          .id(CYCLE_PARENT_ID)
          .datasetKey(tmpProjectKey)
          .scientificName("Cycle parent holder")
          .rank(Rank.UNRANKED)
          .type(NameType.PLACEHOLDER)
          .origin(Origin.OTHER)
          .build();
        n.applyUser(user);
        session.getMapper(NameMapper.class).create(n);
        Taxon cycleParent = new Taxon(n);
        cycleParent.setDatasetKey(tmpProjectKey);
        cycleParent.setId(CYCLE_PARENT_ID);
        // a root taxon if no incertae sedis is configured
        cycleParent.setParentId(incertaeId());
        cycleParent.setStatus(TaxonomicStatus.PROVISIONALLY_ACCEPTED);
        cycleParent.setOrigin(Origin.OTHER);
        cycleParent.applyUser(user);
        tm.create(cycleParent);

        session.commit();
        final DSID<String> key = DSID.root(tmpProjectKey);
        for (String id : cycles) {
          key.id(id);
          num.updateParentId(key, cycleParent.getId(), user);
          adder.addIssue(id, Issue.PARENT_CYCLE);
          session.commit();
        }
        LOG.warn("Resolved {} cycles found in the parent-child classification of dataset {}", cycles.size(), newDatasetKey);
      }

      // look for non existing parents
      var missing = TreeRepair.fixMissingParents(session, tmpProjectKey, incertaeId(), user);
      if (!missing.isEmpty()) {
        LOG.warn("Resolved {} usages with a non existing parent in dataset {}", missing.size(), newDatasetKey);
      }
      session.commit();
    }
  }

  /**
   * @return id of the configured incertae sedis taxon or null if there is none
   */
  @Nullable
  private String incertaeId() {
    return mergeCfg.hasIncertae() ? mergeCfg.incertae.getId() : null;
  }

  /**
   * Follows the synonyms above a usage in the temporary project up to the first accepted name.
   * @return id of that name, or incertae sedis, which can be null, if the synonyms end nowhere or form a loop
   */
  @Nullable
  private String acceptedAncestorOrIncertae(NameUsageMapper num, String id) {
    final Set<String> visited = new HashSet<>();
    var parent = num.getSimpleParent(DSID.of(tmpProjectKey, id));
    while (parent != null && parent.getStatus().isSynonym() && visited.add(parent.getId())) {
      parent = num.getSimpleParent(DSID.of(tmpProjectKey, parent.getId()));
    }
    return parent == null || parent.getStatus().isSynonym() ? incertaeId() : parent.getId();
  }

  /**
   * We copy the tables of the base release here, not the project
   */
  @Override
  <M extends CopyDataset> void copyTable(Class entity, Class<M> mapperClass, SqlSession session) throws InterruptedException {
    int from;
    boolean map;
    checkIfCancelled();
    if (newDatasetKey != tmpProjectKey) {
      // this is the second copy step from the tmpProject to the actual release using the mapped IDs!
      from = tmpProjectKey;
      map = true;
    } else {
      map = false;
      if (entity.equals(SectorPublisher.class) || entity.equals(SectorProfile.class)) {
        // we copy publisher entities from the project and all the rest from the base release with the new ids already.
        // Profiles come from the project, too: the merge syncs of this release are resolved against the project's
        from = projectKey;
      } else {
        // copy all data from the base release
        from = baseReleaseKey;
      }
    }

    int count = session.getMapper(mapperClass).copyDataset(from, newDatasetKey, map);
    session.commit();
    LOG.info("Copied {} {}s from {} to {}", count, entity.getSimpleName(), from, newDatasetKey);
  }

  /**
   * This updates the merge sector metrics with the final counts.
   * We do this at the very end as homotypic grouping and other final changes have impact on the sectors.
   */
  private void buildSectorMetrics() throws InterruptedException {
    checkIfCancelled();
    final LocalDateTime start = LocalDateTime.now();
    // sector metrics
    for (Sector s : sectors) {
      if (s.getSyncAttempt() != null) {
        var sim = siDao.getAttempt(sectorProjectKey.id(s.getId()), s.getSyncAttempt());
        LOG.info("Build metrics for sector {}", s);
        siDao.updateMetrics(sim, newDatasetKey);
      }
    }
    DateUtils.logDuration(LOG, "Building sector metrics", start);
  }

  /**
   * TEMPORARY, to be removed with XReleaseConfig.baseSourceBareNames once the extended release on the annual base
   * release 2026 is published.
   * Copies the unavailable bare names of the sources of all attach and union sectors of the base release into the
   * temporary project, so they block merged names and end up in the release. The sources are read as they are now,
   * which can be a newer import than the one the base release synced. A source that is being imported is skipped.
   */
  private void copyBaseSourceBareNames() throws InterruptedException {
    if (!xCfg.baseSourceBareNames) {
      return;
    }
    if (!settings.isEnabled(Setting.UNAVAILABLE_BARE_NAMES)) {
      LOG.warn("The release config asks for the bare names of the base sources, but the project has the setting {} off. None are read",
        Setting.UNAVAILABLE_BARE_NAMES);
      return;
    }
    checkIfCancelled();
    final LocalDateTime start = LocalDateTime.now();
    int names = 0;
    int skipped = 0;
    var baseSectors = BaseSourceBareNames.sectors(factory, tmpProjectKey);
    LOG.info("Read the unavailable bare names of the sources of {} base sectors", baseSectors.size());
    for (Sector s : baseSectors) {
      checkIfCancelled();
      final int sourceKey = s.getSubjectDatasetKey();
      var holder = DatasetLock.tryLock(sourceKey, getKey(), DatasetLock.Mode.SHARED);
      if (holder != null) {
        LOG.warn("Skip the bare names of base source {} for sector {}: it is being changed by job {}, e.g. an import",
          sourceKey, s.getId(), holder);
        skipped++;
        continue;
      }
      try {
        names += BaseSourceBareNames.copy(factory, ni, s, user);
      } finally {
        DatasetLock.unlock(sourceKey, getKey());
      }
    }
    LOG.info("Copied {} unavailable bare names from the sources of {} base sectors, {} skipped", names, baseSectors.size(), skipped);
    DateUtils.logDuration(LOG, "Reading bare names of base sources", start);
  }

  protected void mergeSectors() throws Exception {
    mergeSectors(Integer.MAX_VALUE);
  }

  /**
   * We do all extended work here, e.g. sector merging
   */
  protected void mergeSectors(int maxSectors) throws Exception {
    checkIfCancelled();
    // prepare merge handler config instance
    LOG.info("Start merging {} sectors", sectors.size());
    final LocalDateTime start = LocalDateTime.now();
    final int size = sectors.size();
    int counter = 0;
    failedSectors.clear();
    // sequential id generators for extended records
    final Supplier<String> nameIdGen = new XIdGen();
    final Supplier<String> typeMaterialIdGen = new XIdGen();
    updateState(ImportState.INSERTING);
    // sources are read live from their partitions for the whole merge, so they must not be imported meanwhile
    final Map<Integer, String> refusedSources = lockSources();
    try {
      for (Sector s : sectors) {
        if (counter >= maxSectors) {
          LOG.warn("Stop merging as we reached the debug limit of {} sectors", maxSectors);
          break;
        }

        LOG.info("Merge {}. #{} out of {}", s, counter++, size);
        // the sector might not have been copied to the xrelease yet - we only copied all sectors from the base release, not the project.
        // create only if missing
        try (SqlSession session = factory.openSession(true)) {
          SectorMapper sm = session.getMapper(SectorMapper.class);
          if (!sm.exists(s)) {
            // the sector belongs to the tmp project,
            // but the targetID points to the project ids, not the tmp dataset ids which use the stable base release identifiers
            SectorSync.rematchSectorTarget(s, s.getDatasetKey(), session);
            sm.createWithID(s);
          }
        }
        checkIfCancelled();
        if (refusedSources.containsKey(s.getSubjectDatasetKey())) {
          fail(s, refusedSources.get(s.getSubjectDatasetKey()));
          continue;
        }
        SectorSync ss;
        try {
          // sector syncs require the project key where we store all sync attempts
          var skey = DSID.of(projectKey, s.getId());
          ss = syncFactory.release(skey, tmpProjectKey, mergeCfg, matcher, nameIdGen, typeMaterialIdGen, usageIdGen, fullUser.getKey());
          ss.runEmbedded(syncFactory.getJobDao());
          if (ss.getStatus() == JobStatus.CANCELED) {
            // the merge runs on our thread, so the interrupt it reacted to was meant for this release. It took the flag with
            // it, and going on would release what was merged so far or end as a failure without an error
            throw new InterruptedException("Extended release " + getKey() + " was cancelled while merging " + s);
          }
          if (ss.getStatus() != JobStatus.FINISHED){
            fail(s, ss.getStatus() + ": " + Objects.requireNonNullElse(ss.getState().getError(), "no error recorded"));
            if (mergeCfg.xCfg.failOnSyncErrors) {
              throw new SyncException(ss.lastException());
            }
            LOG.error("Failed to sync {} with status={}, error={}", s, ss.getStatus(), ss.getState().getError(), ss.lastException());
          } else {
            // copy remaining merge decisions
            copyMergeDecisions(ss.getDecisions().values());
            // copy attempts to local instances as it finished successfully
            s.setSyncAttempt(ss.getState().getAttempt());
            // and also update our release copy!
            try (SqlSession session = factory.openSession(true)) {
              SectorMapper sm = session.getMapper(SectorMapper.class);
              sm.updateReleaseAttempts(DSID.of(projectKey, s.getId()), newDatasetKey);
            }
          }
        } catch (NotFoundException e) {
          fail(s, "sector was deleted");
          LOG.error("Sector {} was deleted. No sync possible", s);
          // remove from release
          try (SqlSession session = factory.openSession(true)) {
            SectorMapper sm = session.getMapper(SectorMapper.class);
            sm.delete(DSID.of(newDatasetKey, s.getId()));
          }
        }
      }
    } finally {
      unlockSources();
    }
    writeFailedSectors();
    LOG.info("All {} sectors merged, {} failed", counter, failedSectors.size());
    DateUtils.logDuration(LOG, "Merging sectors", start);
    matcher=null; // release matcher memory
  }

  /**
   * We use tmp uuids for names initially created without authorship, see https://github.com/CatalogueOfLife/backend/issues/1407
   * Assign final, stable ids to those.
   * @throws Exception
   */
  private void mapTmpIDs() throws InterruptedException {
    checkIfCancelled();
    var start = LocalDateTime.now();
    final int startKey = usageIdGen.peek();
    LOG.debug("Next key for stable IDs before mapping will be {}", startKey);
    usageIdGen.mapTempIds();
    DateUtils.logDuration(LOG, "ID provider", start);
  }

  private void copyMergeDecisions(Collection<EditorialDecision> decisions) {
    int counter = 0;
    int existed = 0;
    try (SqlSession session = factory.openSession(false)) {
      DecisionMapper dm = session.getMapper(DecisionMapper.class);
      for (var d : decisions) {
        // we create decisions on the fly to auto block - ignore those
        if (d.getId() != null) {
          d.setDatasetKey(newDatasetKey);
          if (!dm.existsWithKeyOrSubject(d)) {
            dm.createWithID(d);
            counter++;
          } else {
            existed++;
          }
        }
      }
      session.commit();
      LOG.info("Copied {} new merge decisions to {}. {} already existed", counter, newDatasetKey, existed);
    }
  }

  public int getFailedSyncs() {
    return failedSectors.size();
  }

  public List<FailedSector> getFailedSectors() {
    return failedSectors;
  }

  private void fail(Sector s, String reason) {
    var fs = new FailedSector(s.getId(), s.getSubjectDatasetKey(), reason);
    LOG.warn("Merge sector failed: {}", fs);
    failedSectors.add(fs);
  }

  /**
   * Takes a shared lock on every source dataset of the merge sectors, so an import of a source waits until the merge
   * is done. A source that is locked exclusively by a running import, or is empty, e.g. after an import failed while
   * deleting its old data, is refused: merging it would drop its names from the release.
   *
   * @return the refused sources with the reason why
   */
  private Map<Integer, String> lockSources() {
    Map<Integer, String> refused = new HashMap<>();
    try (SqlSession session = factory.openSession(true)) {
      var nm = session.getMapper(NameMapper.class);
      for (var s : sectors) {
        int key = s.getSubjectDatasetKey();
        if (lockedSources.contains(key) || refused.containsKey(key)) continue;
        var holder = DatasetLock.tryLock(key, getKey(), DatasetLock.Mode.SHARED);
        if (holder != null) {
          refused.put(key, "source dataset " + key + " is being changed by job " + holder + ", e.g. an import");
        } else {
          lockedSources.add(key);
          if (!nm.hasData(key)) {
            refused.put(key, "source dataset " + key + " is empty");
          }
        }
      }
    }
    LOG.info("Locked {} merge sources, refused {}: {}", lockedSources.size(), refused.size(), refused);
    return refused;
  }

  private void unlockSources() {
    lockedSources.forEach(key -> DatasetLock.unlock(key, getKey()));
    LOG.info("Unlocked {} merge sources", lockedSources.size());
    lockedSources.clear();
  }

  /**
   * Writes failed-sectors.tsv to the release report, always, so its absence never has to be interpreted.
   */
  private void writeFailedSectors() {
    File f = new File(cfg.reportDir(projectKey, attempt), "failed-sectors.tsv");
    f.getParentFile().mkdirs();
    try (var w = UTF8IoUtils.writerFromFile(f)) {
      w.write("sectorKey\tsubjectDatasetKey\treason\n");
      for (var fs : failedSectors) {
        w.write(fs.sectorKey() + "\t" + fs.subjectDatasetKey() + "\t" + fs.reason().replaceAll("\\s+", " ") + "\n");
      }
    } catch (IOException e) {
      LOG.error("Failed to write the failed sectors report {}", f, e);
    }
  }

  /**
   * Goes through all accepted infraspecies and checks if a matching autonym exists,
   * creating missing autonyms where needed.
   * An autonym is an infraspecific taxon that has the same species and infraspecific epithet.
   * We do this last to not persistent autonyms that we dont need after basionyms are grouped or status has changed for some other reason.
   *
   * Updates implicit names to be accepted (not doubtful) and removes implicit taxa with no children if configured to do so.
   */
  protected void cleanImplicitTaxa() throws InterruptedException {
    checkIfCancelled();
    LOG.warn("Clean implicit taxa - not implemented");
  }

  /**
   * Iterates over the entire tree of accepted names, validates taxa and resolves data.
   */
  protected void validateAndCleanTree() throws InterruptedException {
    checkIfCancelled();
    LOG.info("Clean, validate & produce taxon metrics for entire xrelease {}", newDatasetKey);
    final AtomicInteger counter = new AtomicInteger();
    final LocalDateTime start = LocalDateTime.now();
    // the read session must not autocommit: the postgres driver ignores the fetch size then and buffers the whole tree.
    // Its transaction is busy while the slow tree query runs and then only idles between fetches.
    // The metrics only ever insert, so they get a batch session of their own: one round trip per taxon used to cost
    // more than the validation, and the cleaner's session must stay a simple one as it reads and writes alike.
    try (SqlSession sessionRO = factory.openSession(false);
         SqlSession session = factory.openSession(false);
         SqlSession metricsSession = factory.openSession(ExecutorType.BATCH, false)
    ) {
      // nothing may touch session before the traversal streams: the path sorted tree query takes longer than the
      // idle-in-transaction timeout of prod postgres on COL and a transaction opened here gets killed, see #1605
      var consumer = new TreeCleanerAndValidator(session, newDatasetKey, xCfg.removeEmptyGenera);
      // add metrics generator to tree traversal
      var stack = consumer.stack();
      TaxonMetricsBuilder mb = new TaxonMetricsBuilder(TaxonMetricsBuilder.tracker(stack), newDatasetKey, metricsSession);
      stack.addHandler(new ParentStack.StackHandler<>() {
        @Override
        public void start(TreeCleanerAndValidator.XLinneanNameUsage n) {
          mb.start(n.getId());
        }

        @Override
        public void end(ParentStack.SNC<TreeCleanerAndValidator.XLinneanNameUsage> n) {
          mb.end(n.usage, n.usage.getSectorKey(), n.usage.getExtinct());
          if (counter.incrementAndGet() % 5000 == 0) {
            session.commit();
            metricsSession.commit();
          }
        }
      });
      // traverse accepted tree - a failure must fail the release, it used to leave most of the tree silently unvalidated
      consumer.validate(sessionRO);
      session.commit();
      metricsSession.commit();
      metrics.setMaxClassificationDepth(consumer.getMaxDepth());
      LOG.info("{} usages out of {} flagged with issues during validation", consumer.getFlagged(), consumer.getCounter());
    }
    DateUtils.logDuration(LOG, TreeCleanerAndValidator.class, start);
  }


  /**
   * Assigns a doubtful status to accepted names that only differ in authorship
   */
  private void flagDuplicatesAsProvisional(SectorPriority prios) throws InterruptedException {
    checkIfCancelled();
    LOG.info("Find homonyms and mark as provisional");
    final LocalDateTime start = LocalDateTime.now();
    try (SqlSession session = factory.openSession(false)) {
      var num = session.getMapper(NameUsageMapper.class);
      var dum = session.getMapper(DuplicateMapper.class);
      var adder = new IssueAdder(newDatasetKey, session);
      // same names with the same rank and code
      var dupes = dum.homonyms(newDatasetKey, Set.of(TaxonomicStatus.ACCEPTED));
      LOG.info("Marking {} homonyms as provisional", dupes.size());

      int counter = 0;
      final DSID<String> key = DSID.root(newDatasetKey);
      for (var d : dupes) {
        int min = Integer.MAX_VALUE;
        for (var u : d.getUsages()) {
          min = Math.min(min, prios.priority(u.getSectorKey()));
        }
        for (var u : d.getUsages()) {
          if (prios.priority(u.getSectorKey()) > min) {
            num.updateStatus(key.id(u.getId()), TaxonomicStatus.PROVISIONALLY_ACCEPTED, user);
            adder.addIssue(u.getId(), Issue.DUPLICATE_NAME);
           if (counter++ % 1000 == 0) {
              session.commit();
            }
          }
        }
      }
      session.commit();
      LOG.info("Changed {} homonyms to provisional status", counter);

    } catch (Exception e) {
      LOG.error("Homonym flagging failed", e);
    }
    DateUtils.logDuration(LOG, "Homonym flagging", start);
  }

}
