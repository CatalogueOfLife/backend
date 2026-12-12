package life.catalogue.assembly;

import life.catalogue.api.exception.NotFoundException;
import life.catalogue.api.model.DSID;
import life.catalogue.api.model.Identifier;
import life.catalogue.api.model.Name;
import life.catalogue.api.model.NameUsageBase;
import life.catalogue.api.model.Sector;
import life.catalogue.api.model.SimpleName;
import life.catalogue.api.model.SimpleNameCached;
import life.catalogue.api.model.SimpleNameClassified;
import life.catalogue.api.model.SimpleNameVerbatim;
import life.catalogue.api.model.Synonym;
import life.catalogue.api.model.Taxon;
import life.catalogue.api.model.VerbatimSource;
import life.catalogue.api.util.ObjectUtils;
import life.catalogue.api.vocab.DatasetOrigin;
import life.catalogue.api.vocab.EntityType;
import life.catalogue.api.vocab.ImportState;
import life.catalogue.api.vocab.InfoGroup;
import life.catalogue.api.vocab.Issue;
import life.catalogue.api.vocab.MatchType;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.cache.CacheLoader;
import life.catalogue.cache.LatestDatasetKeyCache;
import life.catalogue.cache.UsageCache;
import life.catalogue.common.tax.AuthorshipNormalizer;
import life.catalogue.dao.CopyUtil;
import life.catalogue.dao.TypeMaterialIds;
import life.catalogue.dao.DatasetInfoCache;
import life.catalogue.dao.SectorDao;
import life.catalogue.dao.SectorImportDao;
import life.catalogue.dao.TreeRepair;
import life.catalogue.db.SectorProcessable;
import life.catalogue.db.mapper.NameMapper;
import life.catalogue.db.mapper.NameMatchMapper;
import life.catalogue.db.mapper.NameUsageMapper;
import life.catalogue.db.mapper.SectorMapper;
import life.catalogue.db.mapper.SynonymMapper;
import life.catalogue.db.mapper.TaxonMapper;
import life.catalogue.db.mapper.VerbatimSourceMapper;
import life.catalogue.es.indexing.NameUsageIndexService;
import life.catalogue.event.EventBroker;
import life.catalogue.matching.Equality;
import life.catalogue.matching.IdentifierScopeResolver;
import life.catalogue.matching.NameIdentity;
import life.catalogue.matching.UsageMatch;
import life.catalogue.matching.UsageMatcher;
import life.catalogue.matching.authorship.AuthorComparator;
import life.catalogue.matching.nidx.NameIndex;

import org.gbif.nameparser.api.Rank;

import java.io.File;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

import javax.annotation.Nullable;

import com.google.common.annotations.VisibleForTesting;

import org.apache.ibatis.cursor.Cursor;
import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Delegates the higher classification of a project to a source taxonomy.
 *
 * <p>Unlike {@link SectorSync} which pulls a sub-tree from a source dataset down into a project, a
 * HierarchySync walks <em>upwards</em> from project name usages that already carry source-dataset
 * identifiers and copies the missing higher classification into the project. It runs in four
 * sequential phases inside the standard {@link SectorRunnable} lifecycle:
 *
 * <ol>
 *   <li><b>Phase 1 — upward classification copy.</b>
 *       Streams every project usage; for those carrying an identifier whose scope (resolved via
 *       {@link IdentifierScopeResolver}) maps to the source dataset, the source's parent chain is
 *       walked and every ancestor whose rank is strictly higher than {@link Rank#GENUS} is collected.
 *       The unioned ancestor set is inserted into the project parents-before-children using a
 *       topological sort over {@code parent_id} (rank ordinals are unreliable — UNRANKED / OTHER
 *       sit at the bottom regardless of tree position). Every inserted record is tagged with the
 *       sector's id and {@link Sector.Mode#HIERARCHY}, plus a source-dataset identifier so future
 *       runs can match by id. When a match is a source synonym whose accepted taxon below genus has no
 *       project equivalent, that accepted is imported too, so phase 2 can demote to it (backend#1582), together
 *       with the accepted taxa up to its species. A project synonym identified as an accepted source ancestor is
 *       promoted in place instead of importing a copy of it.
 *       Finally each project usage accepted in both project and source is rewired to its closest
 *       project ancestor; synonyms and usages about to be demoted are intentionally not rewired
 *       (their {@code parent_id} must end up pointing at an accepted taxon, not a higher-rank
 *       ancestor). Project usages lacking a source identifier are re-matched against the source by
 *       name first. So are project synonyms whose source identifiers all went stale, for an EXACT or VARIANT
 *       match only. EXACT and VARIANT matches are treated like identifier matches and gain the source
 *       identifier; the remaining full and higher-rank (HIGHERRANK) matches nest the usage under the
 *       resolved genus-or-higher anchor (importing it, or reusing an equivalent project node)
 *       and are flagged with {@code Issue.MATCHING_HIGHERRANK}; status, synonymy and authorship
 *       are left untouched for these.</li>
 *   <li><b>Phase 2 — taxonomic-status realignment.</b>
 *       For every match the source's status is loaded and compared to the project usage. Cases:
 *       both accepted is a no-op (handled by phase 1); accepted→synonym demotes via
 *       {@link NameUsageMapper#updateParentAndStatus} with parent set to the project's equivalent
 *       of the source's accepted parent, moving the demoted usage's synonyms and children along to that parent and
 *       flagging accepted children whose name no longer fits it {@link Issue#PARENT_NAME_MISMATCH};
 *       synonym→accepted promotes the same way; both-synonym
 *       retargets the parent (and aligns the synonym subtype) to match the source. Unresolvable
 *       cases (source's parent has no project equivalent) are logged and left untouched.</li>
 *   <li><b>Phase 3 — synonymy copy.</b>
 *       For every project taxon that ends up accepted and has a source match — the freshly
 *       imported above-genus ancestors plus matched project usages whose post-phase-2 status is
 *       accepted — the source's synonyms are listed via {@link SynonymMapper#listByTaxon} and
 *       copied into the project under the project's accepted taxon, tagged with the sector's key
 *       and identified back to the source. Synonyms whose source id is already represented in the
 *       project (an existing matched project usage or an imported ancestor) are skipped to avoid
 *       duplicates, and the synonyms of one source taxon are copied once only. Pre-existing project synonyms aren't
 *       touched and survive re-runs.</li>
 *   <li><b>Phase 4 — authorship enrichment.</b>
 *       For every matched project usage the source name's authorship is copied onto the existing
 *       project name according to the sector's {@link Sector#getAuthorshipUpdate()} setting
 *       ({@link Sector.AuthorshipUpdate#NONE} skips, {@link Sector.AuthorshipUpdate#MISSING} only
 *       fills names lacking an authorship, {@link Sector.AuthorshipUpdate#ALWAYS} overwrites). The
 *       authorship's provenance is recorded as an {@link InfoGroup#AUTHORSHIP} secondary source on
 *       the project name's verbatim source. These names are pre-existing project data (not tagged
 *       with this sector) so they survive {@code deleteBySector}; the secondary source is simply
 *       re-pointed on every run.</li>
 * </ol>
 *
 * <p>Records produced by the sync are tagged with the sector's {@code sectorKey} and
 * {@link Sector.Mode#HIERARCHY}, so a previous run is wiped via
 * {@link SectorProcessable#deleteBySector(DSID)} before a new one starts — making the job
 * repeatable.
 *
 * <p>The source dataset is held in {@link Sector#getSubjectDatasetKey()}: if that dataset is a
 * {@link DatasetOrigin#PROJECT}, the latest public release is resolved at run time
 * (X-Release vs plain Release controlled by {@link Sector#isUseXRelease()}). Concrete RELEASE,
 * XRELEASE or EXTERNAL dataset keys are used as-is. See {@code docs/HIERARCHY-SYNC.md} for the
 * full pipeline reference.
 *
 * <h2>Limitations / Future work</h2>
 *
 * <ul>
 *   <li><b>Convergence for full matches</b> — name-matched usages are placement-only and never gain
 *       the source identifier, so a full EXACT match is re-matched by name on every run rather than
 *       converging into the identifier path.</li>
 *   <li><b>Classification-context matching</b> — floating usages are matched on their name's implied
 *       genus only; a reconstructed project classification could disambiguate homonyms further.</li>
 *   <li><b>Performance batching</b> — phase 2 / 3 do per-match {@code NameUsageMapper#get} and
 *       {@code SynonymMapper#listByTaxon} queries. For very large projects these can be batched
 *       via {@code listByIds} or a streaming join.</li>
 *   <li><b>Phase-1 name-match cost</b> — the name-match fallback runs a per-usage source matcher
 *       lookup for every accepted usage lacking a source identifier. It shares the single
 *       identifier-discovery stream ({@link #discoverMatches}), so there is no second full scan; if
 *       the per-usage match ever dominates it could be gated by a cheap names-index pre-filter.</li>
 * </ul>
 */
public class HierarchySync extends SectorRunnable {
  private static final Logger LOG = LoggerFactory.getLogger(HierarchySync.class);
  // shared identifiers listed in the sync warning, Archis has 22
  private static final int MAX_SHARED_IDS_LISTED = 250;

  private final SectorImportDao sid;
  /** Builds a matcher against the project dataset; used to dedup ancestors before importing them. */
  private final Function<SqlSession, UsageMatcher> projectMatcherSupplier;
  /** Builds a matcher against an arbitrary dataset; used to match floating project usages against the source. */
  private final BiFunction<Integer, SqlSession, UsageMatcher> sourceMatcherProvider;
  private final LatestDatasetKeyCache latestKeyCache;
  private final @Nullable IdentifierScopeResolver scopeResolver;
  /** Matches the names the sync imports. Without a match a release keeps their temporary project id, see data#1885. */
  private final NameIndex nameIndex;

  /** Source dataset to read the higher classification from. Resolved during {@link #init()}. */
  private int sourceDatasetKey;

  // Shared state between phases — populated in phase 1, read by phase 2 + 3
  /** project usage id -> matched source usage id (all matches, regardless of status). */
  private final Map<String, String> projectMatches = new LinkedHashMap<>();
  /** project usage id -> its current TaxonomicStatus at sync start. */
  private final Map<String, TaxonomicStatus> projectStatuses = new HashMap<>();
  /** project usage id -> its current parent_id (captured for matched usages; populated lazily for non-matched
   *  parents we touch via the cycle guard / synonym walk-up). */
  private final Map<String, String> projectParents = new HashMap<>();
  /** source usage id -> newly created project usage id (ancestors imported in phase 1). */
  private final Map<String, String> sourceToProject = new HashMap<>();
  /** source usage id -> matched project usage id (reverse of projectMatches; built eagerly at start of phase 1). */
  private Map<String, String> matchReverse = null;
  /** project usage id -> source anchor id (genus-or-higher) to nest a name-matched usage under. Placement-only. */
  private final Map<String, String> namePlacements = new LinkedHashMap<>();
  /** name matched project usages promoted to a full match (in {@link #projectMatches}), which gain the source identifier. */
  private final Set<String> nameMatched = new LinkedHashSet<>();
  /** source id of an accepted taxon below genus that is missing in the project -> its source ancestor ids, nearest first. */
  private final Map<String, List<String>> acceptedChains = new HashMap<>();
  /** accepted project usages matched to a source synonym. Phase 2 demotes them, so phase 1 neither moves nor reuses them. */
  private final Set<String> pendingDemotes = new HashSet<>();
  /** project usage id -> its rank, for every project usage in {@link #projectMatches}. */
  private final Map<String, Rank> projectRanks = new HashMap<>();
  /** source usage id -> whether its name is an autonym, read on demand. */
  private final Map<String, Boolean> autonyms = new HashMap<>();
  /** the setting foldAutonyms, see {@link #foldable(String, TaxonomicStatus, Rank)} */
  private boolean foldAutonyms;
  // source ids of accepted taxa collected for insertion only because a project synonym is matched to them
  private final Set<String> promotionOnly = new HashSet<>();
  // project usages sharing a source id with the usage that keeps it, being the same name or its former accepted name ->
  // that usage. One taxon in the project already, so they follow it in phase 2, see resolveSharedIds
  private final Map<String, String> sharedIdFollowers = new LinkedHashMap<>();
  // project usage id -> names index id, of the project usages that carry a source id. Tells a shared id's names apart
  private final Map<String, Integer> claimNidx = new HashMap<>();
  /**
   * source id -> project id of the usages the previous run imported, read before they are deleted. A usage imported
   * again for the same source id gets its old id back, so references to it stay valid. Each id is handed out once.
   */
  private final Map<String, String> previousIds = new HashMap<>();
  /**
   * project id -> source id of the usages the previous run imported. A project synonym whose source ids went stale is
   * matched by name with the classification of the taxon its deleted parent had imported, see {@link #discoverMatches}.
   */
  private final Map<String, String> previousSourceIds = new HashMap<>();
  /**
   * The entities other sectors or editors attached to the previous imports. They have to go before the imports can be
   * deleted, and are attached again to whatever represents their source taxon afterwards. Null until detached.
   */
  private ForeignSectorEntities foreignEntities;

  /** Lazily-filled cache for source dataset usages; constructed/closed around the four phases in {@link #doWork()}. */
  private UsageCache sourceCache;
  /** Loader that feeds {@link #sourceCache} on misses via a long-lived read session. */
  private CacheLoader sourceLoader;
  /** Reads the parsed names of source usages through the session of {@link #sourceLoader}. */
  private NameMapper sourceNames;
  /** Next VerbatimSource id to assign (resets at the start of every doWork via getMaxID + 1). */
  private int vsIdGen;

  /** Cap on how many hops we walk to reach an accepted from a matched synonym, or to detect a cycle. */
  private static final int MAX_WALK_DEPTH = 20;
  private final AuthorComparator authComp = new AuthorComparator(AuthorshipNormalizer.INSTANCE);
  private final NameIdentity nameIdentity = new NameIdentity(authComp);

  HierarchySync(DSID<Integer> sectorKey,
                SqlSessionFactory factory,
                NameIndex nameIndex,
                Function<SqlSession, UsageMatcher> projectMatcherSupplier,
                BiFunction<Integer, SqlSession, UsageMatcher> sourceMatcherProvider,
                LatestDatasetKeyCache latestKeyCache,
                EventBroker bus,
                NameUsageIndexService indexService,
                SectorDao sdao,
                SectorImportDao sid,
                @Nullable SyncCounter counter,
                @Nullable IdentifierScopeResolver scopeResolver,
                int user) throws IllegalArgumentException {
    super(sectorKey, true, factory, indexService, sdao, sid, bus, counter, true, user);
    if (sector.getMode() != Sector.Mode.HIERARCHY) {
      throw new IllegalArgumentException("HierarchySync requires a sector with mode HIERARCHY, got " + sector.getMode());
    }
    this.sid = sid;
    this.nameIndex = nameIndex;
    this.projectMatcherSupplier = projectMatcherSupplier;
    this.sourceMatcherProvider = sourceMatcherProvider;
    this.latestKeyCache = latestKeyCache;
    this.scopeResolver = scopeResolver;
    // one job that changes the whole project: its phase counters and the shared identifiers are worth a job log
    this.logToFile = true;
  }

  @Override
  protected boolean requiresCompliantSettings() {
    return true;
  }

  @Override
  void init() throws Exception {
    super.init(false);
    nameIndex.assertOnline();
    sourceDatasetKey = resolveSourceDatasetKey();
    LOG.info("HierarchySync sector {}: resolved source dataset {} (configured subject dataset {}, useXRelease={})",
      sectorKey, sourceDatasetKey, subjectDatasetKey, sector.isUseXRelease());
  }

  /**
   * Resolves the effective source dataset to read the higher classification from.
   * If the configured subject dataset is a PROJECT, the latest public (X)Release is picked
   * according to {@link Sector#isUseXRelease()}. Other origins are used as-is.
   */
  private int resolveSourceDatasetKey() {
    DatasetInfoCache.DatasetInfo info = DatasetInfoCache.CACHE.info(subjectDatasetKey);
    DatasetOrigin origin = info.origin;
    if (origin == DatasetOrigin.PROJECT) {
      Integer key = latestKeyCache.getLatestRelease(subjectDatasetKey, sector.isUseXRelease());
      if (key == null) {
        throw new NotFoundException(String.format(
          "No public %s found for project %d configured as hierarchy source of sector %s",
          sector.isUseXRelease() ? "XRelease" : "Release", subjectDatasetKey, sectorKey));
      }
      return key;
    }
    if (origin == DatasetOrigin.RELEASE || origin == DatasetOrigin.XRELEASE || origin == DatasetOrigin.EXTERNAL) {
      return subjectDatasetKey;
    }
    throw new IllegalArgumentException("Unsupported source dataset origin " + origin + " for hierarchy sync of sector " + sectorKey);
  }

  @Override
  void doWork() throws Exception {
    // Lazy-fill cache for the source dataset, shared across all phases — avoids per-match
    // classification CTEs and per-match source row fetches on larger projects.
    final File cacheFile = new File(System.getProperty("java.io.tmpdir"),
      "HierarchySync-UC-" + sectorKey.getId() + "-" + UUID.randomUUID());
    boolean deleted = false;
    try (UsageCache cache = UsageCache.mapDB(sourceDatasetKey, cacheFile);
         SqlSession loaderSession = factory.openSession(true)) {
      this.sourceCache = cache;
      this.sourceLoader = new CacheLoader.MybatisSession(loaderSession, sourceDatasetKey);
      this.sourceNames = loaderSession.getMapper(NameMapper.class);
      this.foldAutonyms = !Boolean.FALSE.equals(sector.getSettings().getFoldAutonyms());

      setStep(ImportState.DELETING);
      readPreviousImports();
      // only reattach what was detached for good - a failed detach rolls back
      var foreign = new ForeignSectorEntities(factory, sector);
      foreign.detach();
      foreignEntities = foreign;
      deleteOld();
      deleted = true;
      // from here on the project no longer holds what the last successful attempt measured,
      // so a failure must not leave sector.sync_attempt pointing at it - see pinFailedAttempt()
      markDataDestroyed();
      checkIfCancelled();

      // verbatim_source ids are dataset-wide; start fresh from the current max after old sec records are wiped
      try (SqlSession s = factory.openSession(true)) {
        vsIdGen = s.getMapper(VerbatimSourceMapper.class).getMaxID(sectorKey.getDatasetKey()) + 1;
      }
      LOG.info("Hierarchy sector {}: starting new verbatim source ids from {}", sectorKey, vsIdGen);

      setStep(ImportState.INSERTING);
      syncHigherClassification();
      checkIfCancelled();

      setStep(ImportState.MATCHING);
      realignStatus();
      checkIfCancelled();

      if (Boolean.FALSE.equals(sector.getSettings().getCopySynonyms())) {
        LOG.info("Hierarchy sector {}: phase 3 (synonymy copy) is switched off", sectorKey);
      } else {
        setStep(ImportState.INSERTING);
        copySynonymies();
        checkIfCancelled();
      }

      setStep(ImportState.INSERTING);
      alignHigherRanks();
      enrichAuthorship();
      checkIfCancelled();
    } finally {
      this.sourceCache = null;
      this.sourceLoader = null;
      this.sourceNames = null;
      // never mask the error of a failed sync with one of these
      try {
        reattachForeignEntities(deleted);
      } catch (RuntimeException e) {
        LOG.error("Hierarchy sector {}: failed to attach the entities of other sectors again", sectorKey, e);
      }
      if (deleted) {
        try {
          repairDanglingParents();
        } catch (RuntimeException e) {
          LOG.error("Hierarchy sector {}: failed to repair usages with a parent that no longer exists", sectorKey, e);
        }
      }
    }
  }

  @Override
  void doMetrics() throws Exception {
    sid.updateMetrics(state, sectorKey.getDatasetKey());
  }

  @Override
  void updateSearchIndex() throws Exception {
    // Not the sector alone: the sync rewires, promotes, demotes, enriches and flags usages of every other sector, and
    // a moved taxon changes the classification of its whole subtree. The search index of the Archis project still
    // had the parents the attach syncs wrote, while the database had the hierarchy.
    indexService.indexDataset(sectorKey.getDatasetKey());
    LOG.info("Reindexed project {} after the sync of hierarchy sector {}", sectorKey.getDatasetKey(), sectorKey);
  }

  /**
   * Phase 1: walk upwards from each project name usage that carries a source-dataset identifier
   * and copy the missing higher classification into the project. Newly inserted
   * ancestors are tagged with this sector's key. Project usages are then rewired to point at
   * their imported immediate ancestor.
   *
   * <p>Project usages without a source identifier are additionally re-matched against the source by
   * name (in the same stream, see {@link #discoverMatches}) and placed under their resolved anchor.
   */
  private void syncHigherClassification() throws Exception {
    LOG.info("HierarchySync phase 1 (upward classification copy) for sector {} from source dataset {}", sectorKey, sourceDatasetKey);
    final int projectKey = sectorKey.getDatasetKey();
    final String sourceScope = scopeResolver != null ? scopeResolver.resolve(sourceDatasetKey) : null;
    if (sourceScope == null) {
      LOG.warn("Hierarchy sector {}: no identifier scope mapping configured for source dataset {}; identifier-based matching disabled",
        sectorKey, sourceDatasetKey);
    } else {
      LOG.info("Hierarchy sector {}: matching identifiers in scope '{}' against source dataset {}", sectorKey, sourceScope, sourceDatasetKey);
    }

    // Pass 1: single stream over the project — identifier matches (feed phases 2–4) plus a
    // name-match fallback (placement only) for accepted usages without a source identifier.
    discoverMatches(projectKey, sourceScope);

    if (projectMatches.isEmpty() && namePlacements.isEmpty()) {
      LOG.info("Hierarchy sector {}: no project usages matched to source dataset {} - phase 1 has nothing to do", sectorKey, sourceDatasetKey);
      return;
    }
    LOG.info("Hierarchy sector {}: matched {} usages by id, {} fully by name and placed {} by name in source dataset {}",
      sectorKey, projectMatches.size() - nameMatched.size(), nameMatched.size(), namePlacements.size(), sourceDatasetKey);
    // Build matchReverse eagerly so phase 1 rewiring, dedup and phase 2 can resolve source ids through it.
    buildMatchReverse();

    // Pass 2: collect ancestors for id matches (now down to genus) and name-match anchors.
    Map<String, List<String>> sourceChainForAccepted = new LinkedHashMap<>();
    Map<String, SimpleNameCached> ancestorsToInsert = collectAncestors(sourceChainForAccepted);
    LOG.info("Hierarchy sector {}: {} unique ancestors will be imported (before dedup)", sectorKey, ancestorsToInsert.size());

    // Pass 3: insert ancestors top-down with project-side dedup; populates sourceToProject.
    insertAncestorsTopDown(projectKey, ancestorsToInsert, sourceScope);
    reattachForeignEntities(true);

    // Pass 4: rewire id-matched accepted usages to their closest project ancestor.
    rewireProjectParents(projectKey, sourceChainForAccepted);
    identifyNameMatches(projectKey, sourceScope);

    // Pass 5: place name-matched usages under their anchor and flag them.
    placeNameMatches(projectKey);
  }

  /**
   * Builds the {@code source id -> project id} reverse lookup once, eagerly, so it is available to
   * both phase 1 rewiring and phase 2. It is unambiguous: {@link #resolveSharedIds} lets only one
   * project usage claim a source id, and the name match only claims unclaimed ones.
   */
  private void buildMatchReverse() {
    matchReverse = new HashMap<>(projectMatches.size());
    for (Map.Entry<String, String> e : projectMatches.entrySet()) {
      matchReverse.put(e.getValue(), e.getKey());
    }
  }

  /**
   * Streams every project name usage exactly once and classifies it into one of two buckets:
   *
   * <ul>
   *   <li><b>identifier match</b> — the usage carries an identifier whose scope maps to the source
   *       dataset <em>and that identifier still resolves there</em>. Populates {@link #projectMatches} +
   *       {@link #projectStatuses} + {@link #projectParents}; these feed phases 2–4. Only attempted when a
   *       {@code sourceScope} is configured. An id the source has since deleted or reissued does not count
   *       — the usage falls through to the name match rather than being left unplaced for good.</li>
   *   <li><b>name-match fallback</b> — an accepted taxon <em>without</em> a usable source identifier whose
   *       name matches the source dataset (with higher-rank fallback), see {@link #nameMatchCandidate}.
   *       An unsnapped EXACT or VARIANT match of an unclaimed source usage is as good as an identifier match
   *       and joins {@link #projectMatches}, recorded in {@link #nameMatched}. Other CANONICAL, HIGHERRANK and
   *       snapped matches yield a genus-or-higher source anchor recorded in {@link #namePlacements} (placement
   *       only); ambiguous / no matches and synonyms are skipped.</li>
   * </ul>
   *
   * The project is scanned exactly once. The scan also collects the whole project tree as
   * {@link SimpleName}s so the name-match pass that follows it can hand each query its own classification
   * — without one, {@link UsageMatcher} skips its taxonomic group filter and a name can match a homonym
   * in another kingdom. The source matcher is opened once for that pass.
   */
  private void discoverMatches(int projectKey, @Nullable String sourceScope) {
    // Every project usage as a lightweight SimpleName, keyed by its id. The name-match fallback needs the
    // usage's own classification - UsageMatcher only applies its taxonomic group filter when the query
    // carries one - and that can only be walked once the whole tree is known, as the stream is in no
    // particular order. So the stream collects, and the matching runs afterwards. One SimpleName per usage
    // is in line with the other project wide maps this class already keeps.
    final Map<String, SimpleName> projectUsages = new HashMap<>();
    // ids to name match, in stream order so placements stay deterministic
    final List<String> floating = new ArrayList<>();
    final Set<String> sectorTargets = loadSectorTargets(projectKey);
    // identifier matches by source id. Sources hand the same id to more than one name, see resolveSharedIds
    final Map<String, List<SimpleName>> idClaims = new LinkedHashMap<>();
    // synonyms whose source ids all went stale, in stream order. Name matched below, see staleSynonymCandidate
    final List<String> staleSynonyms = new ArrayList<>();
    int staleIds = 0;

    // autoCommit=false on the streaming session: the Postgres JDBC driver needs an explicit transaction
    // to keep a server-side cursor (portal) alive across FETCH calls with fetchSize > 0. With
    // autoCommit=true the implicit transaction is committed mid-iteration and the next FETCH would fail
    // with "portal C_NNN does not exist". Mirrors UsageCache.load(SqlSessionFactory).
    try (SqlSession session = factory.openSession(false);
         Cursor<NameUsageBase> cursor = session.getMapper(NameUsageMapper.class).processDataset(projectKey, null, null)) {
      for (NameUsageBase u : cursor) {
        if (Objects.equals(sectorKey.getId(), u.getSectorKey())) {
          continue; // produced by this sector (defensive: should already be wiped by deleteOld())
        }
        projectUsages.put(u.getId(), new SimpleName(u));
        // 1) identifier match (only when a scope is configured); takes precedence over name matching
        String tid = null;
        if (sourceScope != null) {
          // the first id that still resolves. A name match adds the current id next to a stale one, so a usage can carry both
          List<String> ids = sourceIdsByIdentifier(u, sourceScope);
          tid = ids.stream().filter(this::sourceIdExists).findFirst().orElse(null);
          if (tid == null && !ids.isEmpty()) {
            // the source deleted or reissued these ids. Trusting their mere presence would shadow the name match
            // below for good and leave the usage unplaced, so treat the usage as unidentified instead.
            staleIds++;
            if (staleSynonymCandidate(projectUsages.get(u.getId()))) {
              staleSynonyms.add(u.getId());
            }
          }
        }
        if (tid != null) {
          idClaims.computeIfAbsent(tid, k -> new ArrayList<>()).add(projectUsages.get(u.getId()));
          if (u.getName().getNamesIndexId() != null) {
            claimNidx.put(u.getId(), u.getName().getNamesIndexId());
          }
          continue;
        }
        // 2) name-match fallback for accepted taxa without a usable source identifier (placement only)
        if (nameMatchCandidate(projectUsages.get(u.getId()), sectorTargets)) {
          floating.add(u.getId());
        }
      }
    } catch (java.io.IOException e) {
      throw new RuntimeException("Failed to stream project usages of dataset " + projectKey, e);
    }
    if (staleIds > 0) {
      LOG.warn("Hierarchy sector {}: {} project usages carry a {} identifier that no longer exists in source dataset {}. Placing them by name instead",
        sectorKey, staleIds, sourceScope, sourceDatasetKey);
    }
    resolveSharedIds(idClaims, sourceScope);

    // now that the project tree is in memory, name match the floating usages with their own classification.
    // A source usage that is already matched by id, or by an earlier name, is only good for placement.
    final Set<String> claimed = new HashSet<>(projectMatches.values());
    try (SqlSession matchSession = factory.openSession(true);
         UsageMatcher sourceMatcher = sourceMatcherProvider.apply(sourceDatasetKey, matchSession)) {
      for (String usageId : floating) {
        SimpleName sn = projectUsages.get(usageId);
        var snc = new SimpleNameClassified<>(new SimpleNameCached(sn), projectClassification(sn, projectUsages));
        UsageMatch m;
        try {
          m = sourceMatcher.parseAndMatch(snc, true);
        } catch (NotFoundException nfe) {
          continue;
        }
        // isMatch() is merely "a usage came back" and is true for AMBIGUOUS, so name the types we accept
        if (m == null || !m.isMatch() || !PLACEMENT_MATCH_TYPES.contains(m.type)) continue;
        if (PROMOTE_MATCH_TYPES.contains(m.type) && !m.ignore && claimed.add(m.usage.getId())) {
          // the very same name: as good as an identifier, so status, synonymy and authorship follow the source.
          // That is what demotes a name the source has as a synonym, see backend#1582
          projectMatches.put(usageId, m.usage.getId());
          projectRanks.put(usageId, sn.getRank());
          projectStatuses.put(usageId, sn.getStatus());
          projectParents.put(usageId, sn.getParent());
          nameMatched.add(usageId);
          continue;
        }
        String anchor = anchorFor(m, sn.getRank());
        if (anchor == null || !needsPlacement(sn, anchor, projectUsages)) continue;
        namePlacements.put(usageId, anchor);
        projectParents.put(usageId, sn.getParent());                      // for cycle guard + skip-if-unchanged
      }
      rescueStaleSynonyms(staleSynonyms, projectUsages, sourceMatcher, claimed);
    }
  }

  /**
   * Is this project usage a synonym whose source identifiers went stale and that may be name matched instead? Synonyms
   * are never name matched otherwise. Unranked and OTHER names are left out for the reason given in
   * {@link #nameMatchCandidate}.
   */
  private static boolean staleSynonymCandidate(SimpleName u) {
    if (u.getStatus() == null || !u.getStatus().isSynonym() || u.getName() == null) return false;
    return u.getRank() != null && u.getRank().notOtherOrUnranked();
  }

  /**
   * Name matches the project synonyms whose source identifiers all went stale. Such a synonym is often a name this
   * sync demoted itself: a synonym is never name matched, and its accepted, an import of the previous run, is gone after
   * {@link #deleteOld()}, so it was left without an accepted name for good. Only the same name counts - an EXACT or
   * VARIANT match the matcher did not snap, of a source usage nothing else claimed - and it is then treated like an
   * identifier match: it gains the current source identifier, phase 1 imports its accepted if the project lacks it and
   * phase 2 retargets or promotes it. Anything else is left to {@link #repairDanglingParents()}.
   */
  private void rescueStaleSynonyms(List<String> staleSynonyms, Map<String, SimpleName> projectUsages, UsageMatcher sourceMatcher,
                                   Set<String> claimed) {
    if (staleSynonyms.isEmpty()) return;
    int rescued = 0;
    for (String usageId : staleSynonyms) {
      SimpleName sn = projectUsages.get(usageId);
      var snc = new SimpleNameClassified<>(new SimpleNameCached(sn), staleSynonymClassification(sn, projectUsages));
      UsageMatch m;
      try {
        m = sourceMatcher.parseAndMatch(snc, false);
      } catch (NotFoundException nfe) {
        continue;
      }
      if (m != null && m.isMatch() && PROMOTE_MATCH_TYPES.contains(m.type) && !m.ignore && claimed.add(m.usage.getId())) {
        projectMatches.put(usageId, m.usage.getId());
        projectRanks.put(usageId, sn.getRank());
        projectStatuses.put(usageId, sn.getStatus());
        projectParents.put(usageId, sn.getParent());
        nameMatched.add(usageId);
        rescued++;
      }
    }
    LOG.info("Hierarchy sector {}: matched {} of {} project synonyms with stale source identifiers by name", sectorKey, rescued,
      staleSynonyms.size());
  }

  /**
   * The classification of a project synonym to name match it with: its accepted and the accepted's project ancestors.
   * When the accepted was an import of the previous run, deleted since, the source classification of the taxon it
   * imported stands in, so the matcher can still apply its taxonomic group filter.
   */
  private List<SimpleNameCached> staleSynonymClassification(SimpleName sn, Map<String, SimpleName> projectUsages) {
    if (sn.getParent() == null) return List.of();
    if (projectUsages.containsKey(sn.getParent())) {
      return projectClassification(sn, projectUsages);
    }
    String sourceId = previousSourceIds.get(sn.getParent());
    if (sourceId != null) {
      try {
        // starts with the formerly imported taxon itself, the synonym's accepted
        return sourceCache.getClassification(sourceId, sourceLoader);
      } catch (NotFoundException e) {
        // the source dropped it as well
      }
    }
    return List.of();
  }

  /**
   * Turns the identifier claims into {@link #projectMatches}, allowing only one project usage per source id. Sources
   * hand the same id to several names - the Archis source gave the synonym Acanthocardia echinatum the id of its
   * accepted name - and letting both follow the source promoted the synonym, leaving two accepted names, see
   * https://github.com/CatalogueOfLife/backend/issues/1593
   *
   * <p>The winner is the usage carrying the source's own name, then the one agreeing with its status, then an accepted
   * one, then the smallest id so the outcome does not depend on the order of the stream.
   *
   * <p>Two kinds of losers are one taxon with the winner and follow it once phase 2 has realigned it, becoming synonyms
   * of the accepted name it resolves to, see {@link #sharedIdFollowers}:
   * <ul>
   *   <li>The accepted name of a winning synonym. Leaving it accepted gave Holostaspella ornata and Holostaspella ornatus
   *   as two accepted names, https://github.com/CatalogueOfLife/checklistbank/issues/1770</li>
   *   <li>The same name: the same names index id, and nothing {@link NameIdentity} finds contradicting in rank,
   *   authorship, code or misapplication. Sources list a name twice, ArchisPlants has Calammophila next to
   *   × Calammophila and an accepted Pastinaca sativa subsp. urens next to a synonym of that name, and one copy stayed
   *   accepted next to the realigned other, https://github.com/CatalogueOfLife/backend/issues/1720
   *   The guard keeps homonyms apart that a wrong identifier joins.</li>
   * </ul>
   *
   * <p>Any other loser is left exactly as it is: not rewired, realigned or enriched, and not placed by name either. It is
   * identified, only not uniquely, and matching such names by name took the informal groups of Prunus domestica subsp.
   * insititia, which carried the id of their subspecies, out of it and into the genus.
   */
  private void resolveSharedIds(Map<String, List<SimpleName>> idClaims, String sourceScope) {
    int losers = 0;
    // one entry per shared id for the sync warning, the only place an editor can look them up
    final List<String> shared = new ArrayList<>();
    for (Map.Entry<String, List<SimpleName>> e : idClaims.entrySet()) {
      List<SimpleName> claims = e.getValue();
      SimpleName winner = claims.get(0);
      if (claims.size() > 1) {
        final SimpleNameCached source = sourceCache.getOrLoad(e.getKey(), sourceLoader);
        winner = claims.stream().min(Comparator
          .comparing((SimpleName sn) -> source == null || !Objects.equals(source.getName(), sn.getName()))
          .thenComparing(sn -> source == null || !sameStatusClass(source.getStatus(), sn.getStatus()))
          .thenComparing(sn -> sn.getStatus() == null || !sn.getStatus().isTaxon())
          .thenComparing(SimpleName::getId)
        ).orElseThrow();
        final List<String> others = new ArrayList<>();
        final NameIdentity.Facts winnerFacts = new NameIdentity.Facts(winner, null);
        for (SimpleName sn : claims) {
          if (sn == winner) continue;
          losers++;
          others.add(sn.getLabel());
          final boolean formerAccepted = sn.getStatus() != null && sn.getStatus().isTaxon()
              && winner.getStatus() != null && winner.getStatus().isSynonym() && sn.getId().equals(winner.getParent());
          if (formerAccepted || sameName(winner, winnerFacts, sn)) {
            sharedIdFollowers.put(sn.getId(), winner.getId());
            projectStatuses.put(sn.getId(), sn.getStatus());
            projectParents.put(sn.getId(), sn.getParent());
          }
        }
        shared.add(e.getKey() + " " + winner.getLabel() + " + " + String.join(" + ", others));
      }
      projectMatches.put(winner.getId(), e.getKey());
      projectRanks.put(winner.getId(), winner.getRank());
      if (winner.getStatus() != null) {
        projectStatuses.put(winner.getId(), winner.getStatus());
      }
      projectParents.put(winner.getId(), winner.getParent());
    }
    if (!shared.isEmpty()) {
      LOG.warn("Hierarchy sector {}: {} project usages share a {} identifier with another project usage. {} follow it as the same name or its " +
        "former accepted name, the others are left untouched", sectorKey, losers, sourceScope, sharedIdFollowers.size());
      shared.forEach(sh -> LOG.info("Hierarchy sector {}: shared {} identifier {}", sectorKey, sourceScope, sh));
      String more = shared.size() > MAX_SHARED_IDS_LISTED ? " and " + (shared.size() - MAX_SHARED_IDS_LISTED) + " more" : "";
      state.addWarning(String.format("%d project usages share a %s identifier with another project usage. The first name of each identifier stands for " +
          "the source taxon, the other names of the same name and its former accepted name become its synonyms and any other is left untouched: %s%s",
        losers, sourceScope, String.join("; ", shared.subList(0, Math.min(MAX_SHARED_IDS_LISTED, shared.size()))), more));
    }
  }

  /**
   * Is a project usage sharing a source identifier with the winner the same name as the winner? Only with the same
   * names index id and nothing contradicting it, so a wrong identifier joining two homonyms, Morus L. and Morus Vieillot,
   * does not make one the synonym of the other. Missing information, like an authorship only one of them has, is no
   * contradiction.
   */
  private boolean sameName(SimpleName winner, NameIdentity.Facts winnerFacts, SimpleName sn) {
    final Integer nidx = claimNidx.get(winner.getId());
    return nidx != null && nidx.equals(claimNidx.get(sn.getId()))
      && !nameIdentity.compare(winnerFacts, new NameIdentity.Facts(sn, null)).isContradicted();
  }

  private static boolean sameStatusClass(@Nullable TaxonomicStatus s1, @Nullable TaxonomicStatus s2) {
    return s1 != null && s2 != null && s1.isTaxon() == s2.isTaxon();
  }

  /**
   * Match types the name-match fallback will place on. Mirrors the whitelist of the ancestor dedup in
   * {@link #findExistingProjectAncestor}, plus HIGHERRANK which is the whole point of the fallback.
   * AMBIGUOUS is deliberately absent: it means the matcher could not tell homonyms apart and picked one.
   */
  private static final Set<MatchType> PLACEMENT_MATCH_TYPES =
    Set.of(MatchType.EXACT, MatchType.VARIANT, MatchType.CANONICAL, MatchType.HIGHERRANK);

  /**
   * Match types that make a name match as good as an identifier match, so it goes through status realignment,
   * synonymy and authorship like one. {@link UsageMatcher} labels a surviving candidate EXACT or VARIANT from the live
   * labels; a VARIANT typically differs by an authorship only one side carries, as clear author conflicts below genus
   * are filtered out before. A snapped match ({@link UsageMatch#ignore}) is the matcher's best guess among several
   * candidates and stays placement only.
   */
  private static final Set<MatchType> PROMOTE_MATCH_TYPES = Set.of(MatchType.EXACT, MatchType.VARIANT);

  /**
   * Is this project usage a floating name the name-match fallback may re-parent?
   *
   * <p>Only accepted taxa qualify - retargeting a synonym's parent is a status change and out of scope.
   * Being at the project root is expected, not disqualifying: placing exactly those names is the point of
   * the fallback. Two further exclusions keep it from moving things it has no business moving:
   *
   * <ul>
   *   <li><b>Unranked and OTHER names.</b> {@link UsageMatcher} skips its rank filter outright for a null
   *       or UNRANKED query (its own comment: external queries often come with no rank) and its
   *       nomenclatural code filter needs a suprageneric rank, so such a name matches any canonical
   *       homonym at any rank in any kingdom. TreeMergeHandler guards the same shape for merge sectors.</li>
   *   <li><b>Sector targets.</b> A taxon other sectors attach into is a structural anchor of the project,
   *       usually a hand made container. Moving it drags every sector's output with it.</li>
   * </ul>
   *
   * Both were needed to place a project's unranked container "Biota" under the plant genus Platycladus,
   * via the botanical genus synonym Biota D.Don ex Endl.
   * See https://github.com/CatalogueOfLife/backend/issues/1575
   */
  private static boolean nameMatchCandidate(SimpleName u, Set<String> sectorTargets) {
    if (u.getStatus() == null || !u.getStatus().isTaxon()) return false;
    if (u.getName() == null) return false;
    Rank rank = u.getRank();
    if (rank == null || !rank.notOtherOrUnranked()) return false;
    return !sectorTargets.contains(u.getId());
  }

  /**
   * The ids every sector of this project attaches its output to.
   */
  private Set<String> loadSectorTargets(int projectKey) {
    Set<String> targets = new HashSet<>();
    try (SqlSession session = factory.openSession(true)) {
      for (Sector s : session.getMapper(SectorMapper.class).listByDataset(projectKey, null, null)) {
        if (s.getTarget() != null && s.getTarget().getId() != null) {
          targets.add(s.getTarget().getId());
        }
      }
    }
    return targets;
  }

  /**
   * Does the given source usage id still resolve in the source dataset?
   * Warms {@link #sourceCache} on the way, which {@link #collectAncestors} reads straight after.
   */
  private boolean sourceIdExists(String sourceId) {
    try {
      return sourceCache.getOrLoad(sourceId, sourceLoader) != null;
    } catch (NotFoundException e) {
      return false;
    }
  }

  /**
   * Walks a project usage's ancestors from the in-memory tree, nearest parent first and root last -
   * the same order {@code UsageMatcherPgStore.buildClassification} produces for candidates. Stops on a
   * dangling parent or a cycle rather than throwing.
   */
  private static List<SimpleNameCached> projectClassification(SimpleName sn, Map<String, SimpleName> projectUsages) {
    var cl = new ArrayList<SimpleNameCached>();
    var visited = new HashSet<String>();
    String cur = sn.getParent();
    while (cur != null && visited.add(cur)) {
      SimpleName p = projectUsages.get(cur);
      if (p == null) break;
      cl.add(new SimpleNameCached(p));
      cur = p.getParent();
    }
    return cl;
  }

  private static List<String> sourceIdsByIdentifier(NameUsageBase u, String sourceScope) {
    List<String> result = new ArrayList<>();
    if (u.getIdentifier() != null) {
      for (Identifier id : u.getIdentifier()) {
        if (sourceScope.equalsIgnoreCase(id.getScope())) {
          result.add(id.getId());
        }
      }
    }
    return result;
  }

  /**
   * Picks the genus-or-higher source anchor for a match. For a HIGHERRANK match the matched usage is
   * already the higher taxon, so it is the anchor. For a full match (the same taxon) the anchor is the
   * nearest classification ancestor at or above genus (the genus, for a species) that is ranked above the usage
   * to place: the classification of a matched synonym starts with its accepted name, and a genus matching a
   * synonym was placed below the accepted genus, Hierochloë below Anthoxanthum. Returns null when no
   * suitable anchor exists (e.g. a full match with no genus-or-higher ancestor).
   *
   * @param rank the rank of the project usage to place
   */
  private @Nullable String anchorFor(UsageMatch m, @Nullable Rank rank) {
    if (m.type == MatchType.HIGHERRANK) {
      return m.usage.getId();
    }
    // EXACT / VARIANT / CANONICAL: walk the matched usage's classification (parent-first) to its genus-or-higher
    if (m.usage.getClassification() != null) {
      for (SimpleNameCached a : m.usage.getClassification()) {
        if (a.getRank() != null && a.getRank().higherOrEqualsTo(Rank.GENUS) && (rank == null || a.getRank().higherThan(rank))) {
          return a.getId();
        }
      }
    }
    return null;
  }

  /**
   * Does a name matched usage need to be placed below the given source anchor? Only if that is a more specific place
   * than the one it has: at the root, below a container without a rank, or below a parent ranked above the anchor,
   * like a species sitting right in a kingdom or in the target of its sector. A usage whose parent is ranked like
   * the anchor or below it has a place in the project's own classification and keeps it. Release 317057 had 14
   * sections of Carex, Ranunculus and Juncus taken out of their subgenus and the subspecies of Lamiastrum luteum
   * taken from their species, each placed directly in the genus.
   *
   * <p>A parent this sync does not know is an import of the previous run, deleted by now: the usage was placed there
   * and its anchor has to be imported again.
   */
  private boolean needsPlacement(SimpleName u, String anchorId, Map<String, SimpleName> projectUsages) {
    if (u.getParent() == null) return true;
    SimpleName parent = projectUsages.get(u.getParent());
    if (parent == null) return true;
    Rank parentRank = parent.getRank();
    if (parentRank == null || !parentRank.notOtherOrUnranked()) return true;
    SimpleNameCached anchor;
    try {
      anchor = sourceCache.getOrLoad(anchorId, sourceLoader);
    } catch (NotFoundException e) {
      return false;
    }
    if (anchor == null || anchor.getRank() == null || !anchor.getRank().notOtherOrUnranked()) return true;
    return parentRank.higherThan(anchor.getRank());
  }

  /**
   * For each matched (project usage, source id) pair, walks the source's parent chain (via
   * {@link #sourceCache}, lazy-filled through {@link #sourceLoader}) and collects every above-genus
   * ancestor that needs to be imported. For each matched ACCEPTED project usage, also records the
   * full source classification chain (immediate parent first, root last) into
   * {@code sourceChainForAccepted} so phase 1's rewire can resolve it to the closest existing
   * project ancestor.
   */
  private Map<String, SimpleNameCached> collectAncestors(Map<String, List<String>> sourceChainForAccepted) {
    Map<String, SimpleNameCached> ancestors = new LinkedHashMap<>();
    // accepted source taxa a project synonym is matched to, with their source chain
    Map<SimpleNameCached, List<String>> promotions = new LinkedHashMap<>();
    for (Map.Entry<String, String> e : projectMatches.entrySet()) {
      // getClassification yields the parent chain including the start node, ordered start-then-parents-up-to-root
      List<SimpleNameCached> chain;
      try {
        chain = sourceCache.getClassification(e.getValue(), sourceLoader);
      } catch (NotFoundException nfe) {
        // source usage or one of its parents could not be loaded — skip this match's chain
        LOG.info("Hierarchy sector {}: classification for source usage {} (matched to project {}) is incomplete - skipping chain: {}",
          sectorKey, e.getValue(), e.getKey(), nfe.getMessage());
        continue;
      }
      List<String> chainIds = new ArrayList<>(Math.max(0, chain.size() - 1));
      // skip element 0 (the start node itself) to match TaxonMapper.classification semantics
      for (int i = 1; i < chain.size(); i++) {
        SimpleNameCached t = chain.get(i);
        chainIds.add(t.getId());
        Rank r = t.getRank();
        if (r != null && r.higherOrEqualsTo(Rank.GENUS)) {
          ancestors.putIfAbsent(t.getId(), t);
        }
      }
      final boolean sourceSynonym = !chain.isEmpty() && chain.get(0).getStatus() != null && chain.get(0).getStatus().isSynonym();
      if (sourceSynonym && chain.size() > 1) {
        // a name of infraspecific rank keeps the autonym, see foldable()
        Rank pr = projectRanks.get(e.getKey());
        collectMissingAccepted(chain, ancestors, pr == null || !pr.isInfraspecific());
      }
      TaxonomicStatus ps = projectStatuses.get(e.getKey());
      if (ps != null && ps.isTaxon() && !chainIds.isEmpty()) {
        if (sourceSynonym) {
          // phase 2 demotes it to a synonym of the source's accepted. Moving the still accepted usage under that
          // accepted's ancestors first put Gyraulus crista into the genus Armiger, see backend#1582
          pendingDemotes.add(e.getKey());
        } else {
          sourceChainForAccepted.put(e.getKey(), chainIds);
        }
      }
      if (ps != null && ps.isSynonym() && !chain.isEmpty() && chain.get(0).getStatus() != null && chain.get(0).getStatus().isTaxon()) {
        promotions.put(chain.get(0), chainIds);
      }
    }

    // A project synonym the source has as an accepted taxon is promoted, and whatever resolves to that taxon before -
    // the parent of an import, a rewire, a placement - has to get the synonym and not its current accepted name, which
    // is often the very usage that becomes its synonym or a synonym of a taxon below it. So the taxon is inserted like
    // an ancestor, top down, and promoteInPlace promotes the synonym then.
    for (Map.Entry<SimpleNameCached, List<String>> p : promotions.entrySet()) {
      final String sourceId = p.getKey().getId();
      if (ancestors.putIfAbsent(sourceId, p.getKey()) == null) {
        promotionOnly.add(sourceId);
        // below genus the direct parent - a species or subgenus - is usually not collected
        acceptedChains.putIfAbsent(sourceId, p.getValue());
      }
    }

    // name-match anchors: import the anchor (genus-or-higher) and its genus-or-higher ancestors so we
    // have a node to nest the placed usage under. Unlike id matches, the anchor (chain element 0) is
    // itself a placement target and must be imported (subject to dedup in insertAncestorsTopDown).
    for (String anchor : namePlacements.values()) {
      if (ancestors.containsKey(anchor)) continue; // already required by an id match or another placement
      List<SimpleNameCached> chain;
      try {
        chain = sourceCache.getClassification(anchor, sourceLoader);
      } catch (NotFoundException nfe) {
        LOG.info("Hierarchy sector {}: classification for name-match anchor {} is incomplete - skipping: {}",
          sectorKey, anchor, nfe.getMessage());
        continue;
      }
      for (SimpleNameCached t : chain) { // includes the anchor itself at element 0
        Rank r = t.getRank();
        if (r != null && r.higherOrEqualsTo(Rank.GENUS)) {
          ancestors.putIfAbsent(t.getId(), t);
        }
      }
    }

    return ancestors;
  }

  /**
   * A matched source synonym whose accepted taxon has no project equivalent: collects that accepted to be imported,
   * so phase 2 has something to demote the project usage to, and records its source ancestors to place it under.
   * Accepted taxa of genus rank or higher are collected as ordinary ancestors already.
   *
   * <p>An infraspecific accepted brings the accepted taxa above it up to its species, unless the project holds one of
   * them, so it is not left directly in the genus without its species: 45 of the 56 PARENT_SPECIES_MISSING issues of
   * the Archis release 317046 were such imports.
   *
   * <p>An accepted autonym the project lacks is folded into its species if the setting foldAutonyms is on and the
   * matched project name is not of infraspecific rank: the walk starts at the species then, see {@link #foldable}.
   *
   * @param chain the source classification of the matched synonym, starting with the synonym itself
   * @param fold whether an autonym the project lacks may be folded into its species
   */
  private void collectMissingAccepted(List<SimpleNameCached> chain, Map<String, SimpleNameCached> ancestors, boolean fold) {
    int start = 1;
    if (fold) {
      final String target = foldedSourceId(chain.get(1).getId());
      for (int i = 1; i < chain.size(); i++) {
        if (chain.get(i).getId().equals(target)) {
          start = i;
          break;
        }
      }
    }
    SimpleNameCached acc = chain.get(start);
    if (acc.getStatus() == null || !acc.getStatus().isTaxon()) return;
    Rank rank = acc.getRank();
    if (rank == null || !rank.notOtherOrUnranked() || rank.higherOrEqualsTo(Rank.GENUS)) return;
    // walk up from the accepted to its species, stopping at anything the project holds already
    for (int i = start; i < chain.size(); i++) {
      SimpleNameCached t = chain.get(i);
      if (i > start && (t.getRank() == null || !(t.getRank() == Rank.SPECIES || t.getRank().isInfraspecific()))) break;
      if (t.getStatus() == null || !t.getStatus().isTaxon()) break;
      if (matchReverse.containsKey(t.getId())) break; // a project usage is matched to it, phase 2 resolves that one
      ancestors.putIfAbsent(t.getId(), t);
      final int parentIdx = i + 1;
      acceptedChains.computeIfAbsent(t.getId(), k -> chain.subList(parentIdx, chain.size()).stream().map(SimpleName::getId).toList());
      if (t.getRank() == Rank.SPECIES) break;
    }
  }

  /**
   * Is a source taxon an autonym the project does not have, to be folded into its species? Only with the setting
   * foldAutonyms. COL keeps the synonyms of a species with subspecies on its autonym, and a project listing species
   * only would otherwise have to take the autonym to place them, while its species gets none of them, see
   * https://github.com/CatalogueOfLife/backend/issues/1720
   * An autonym is in the project when a project usage is matched to it or phase 1 imported it.
   */
  private boolean foldable(String sourceId, @Nullable TaxonomicStatus status, @Nullable Rank rank) {
    if (!foldAutonyms || status == null || !status.isTaxon() || rank == null || !rank.isInfraspecific()) return false;
    if (matchReverse != null && matchReverse.containsKey(sourceId) || sourceToProject.containsKey(sourceId)) return false;
    return autonyms.computeIfAbsent(sourceId, id -> {
      Name n = sourceNames == null ? null : sourceNames.getByUsage(sourceDatasetKey, id);
      return n != null && n.isAutonym();
    });
  }

  /**
   * The source taxon an autonym the project lacks is folded into: the first taxon above it that is no such autonym,
   * provided it is a species or below - the species, or the subspecies of a variety autonym. Otherwise, and for any
   * other taxon, the given id itself.
   */
  private @Nullable String foldedSourceId(@Nullable String sourceId) {
    if (!foldAutonyms || sourceId == null) return sourceId;
    String id = sourceId;
    for (int i = 0; i < MAX_WALK_DEPTH && id != null; i++) {
      SimpleNameCached u;
      try {
        u = sourceCache.getOrLoad(id, sourceLoader);
      } catch (NotFoundException e) {
        return sourceId;
      }
      if (u == null) return sourceId;
      if (!foldable(u.getId(), u.getStatus(), u.getRank())) {
        boolean speciesOrBelow = u.getStatus() != null && u.getStatus().isTaxon() && u.getRank() != null
          && (u.getRank() == Rank.SPECIES || u.getRank().isInfraspecific());
        return i > 0 && speciesOrBelow ? id : sourceId;
      }
      id = u.getParent();
    }
    return sourceId;
  }

  /**
   * Is an ancestor to be inserted still waiting for one of its parents? An imported accepted taxon below genus waits
   * for every collected ancestor on its source chain, as its direct parent - a species or subgenus - is usually never
   * collected at all.
   */
  private boolean awaitsParent(SimpleNameCached cached, Map<String, SimpleNameCached> remaining) {
    List<String> chain = acceptedChains.get(cached.getId());
    if (chain == null) {
      return cached.getParent() != null && remaining.containsKey(cached.getParent());
    }
    return chain.stream().anyMatch(remaining::containsKey);
  }

  /**
   * The project parent for an ancestor being inserted: the project copy of its source parent, or null to make it a
   * project root. An imported accepted taxon below genus goes under the closest ancestor on its source chain the
   * project holds.
   */
  private @Nullable String projectParentFor(SimpleNameCached cached) {
    List<String> chain = acceptedChains.get(cached.getId());
    if (chain == null) {
      return cached.getParent() == null ? null : sourceToProject.get(cached.getParent());
    }
    for (String sourceId : chain) {
      String pid = resolveProjectIdForSource(sourceId);
      if (pid != null) {
        return pid;
      }
    }
    return null;
  }

  /**
   * Resolves a source ancestor to an existing accepted project usage, so we can reuse it instead of
   * importing a duplicate. Resolution order:
   *   1. by identifier — the ancestor's source id is already a matched project usage ({@link #matchReverse});
   *      its accepted equivalent is reused.
   *   2. by name — a single, non-ambiguous, accepted project usage of the same rank matched via the
   *      project matcher. Multiple same-name candidates yield {@link MatchType#AMBIGUOUS} and are not reused.
   *      The query carries the ancestor's source classification, so the matcher's taxonomic group veto keeps a
   *      homonym of another kingdom out, and a project usage already identified as another source taxon is never
   *      reused: the plant genus Morus L. stood in for the bird genus Morus Vieillot and the gannet ended up among
   *      the mulberries (checklistbank#1762).
   * Returns {@code null} when nothing safe to reuse exists (caller imports a fresh copy).
   */
  private @Nullable String findExistingProjectAncestor(SimpleNameCached sourceAncestor, UsageMatcher projectMatcher) {
    // 1. by identifier
    if (matchReverse == null) {
      buildMatchReverse();
    }
    String byId = matchReverse.get(sourceAncestor.getId());
    if (byId != null) {
      String accepted = resolveToAccepted(byId);
      if (accepted != null) {
        return accepted;
      }
    }
    // 2. by name. Genera and binomials have homonyms across codes, so the ancestor is matched with its source
    // classification - the matcher only applies its taxonomic group filter to a query that has one
    UsageMatch m;
    try {
      List<SimpleNameCached> cl = sourceCache.getClassification(sourceAncestor.getId(), sourceLoader);
      var snc = new SimpleNameClassified<>(new SimpleNameCached(new SimpleName(sourceAncestor)), cl.subList(1, cl.size()));
      m = projectMatcher.parseAndMatch(snc, false);
    } catch (NotFoundException e) {
      return null;
    }
    if (m != null && m.isMatch()
        && (m.type == MatchType.EXACT || m.type == MatchType.VARIANT || m.type == MatchType.CANONICAL)
        && m.usage.getRank() == sourceAncestor.getRank()
        && m.usage.getStatus() != null && m.usage.getStatus().isTaxon()) {
      // a project usage identified as another source taxon is that taxon, whatever its name.
      // Without a classification on either side it is all that tells two homonyms apart.
      String identifiedAs = projectMatches.get(m.usage.getId());
      if (identifiedAs != null && !identifiedAs.equals(sourceAncestor.getId())) {
        LOG.debug("Hierarchy sector {}: project usage {} is identified as source usage {}, not reused for its namesake {}",
          sectorKey, m.usage.getId(), identifiedAs, sourceAncestor.getId());
        return null;
      }
      return m.usage.getId();
    }
    return null;
  }

  /**
   * Inserts the collected ancestor taxa into the project, parents before children. Insertion
   * order is a topological sort over {@link Taxon#getParentId()} — rank-based ordering is not
   * reliable because UNRANKED / OTHER ranks have the highest ordinals despite sitting anywhere in
   * the tree.
   *
   * <p>Each inserted usage carries this sector's key and mode, plus a source-dataset identifier so
   * future runs can match by id.
   *
   * Populates {@link #sourceToProject} as it inserts.
   */
  private void insertAncestorsTopDown(int projectKey, Map<String, SimpleNameCached> ancestors, @Nullable String sourceScope) {
    // remaining = pending ancestors keyed by source id. We pull out batches whose parent has already
    // been inserted (or is outside our required set / null), then loop until empty.
    Map<String, SimpleNameCached> remaining = new LinkedHashMap<>(ancestors);
    int inserted = 0;
    int promoted = 0;

    try (SqlSession batch = factory.openSession(ExecutorType.BATCH, false);
         SqlSession read = factory.openSession(true);
         UsageMatcher projectMatcher = projectMatcherSupplier.apply(read)) {
      NameUsageMapper num = batch.getMapper(NameUsageMapper.class);
      NameUsageMapper readNum = read.getMapper(NameUsageMapper.class);
      VerbatimSourceMapper vsm = batch.getMapper(VerbatimSourceMapper.class);
      TaxonMapper readTm = read.getMapper(TaxonMapper.class);
      while (!remaining.isEmpty()) {
        // find every ancestor whose parent is already resolved: parent_id is null, or parent is not in
        // our required set (so we'll attach it as a project root), or parent has already been inserted
        List<SimpleNameCached> ready = new ArrayList<>();
        for (SimpleNameCached cached : remaining.values()) {
          if (!awaitsParent(cached, remaining)) {
            ready.add(cached);
          }
        }
        if (ready.isEmpty()) {
          // no progress means a cycle among the remaining parent_id refs — bail loudly
          LOG.warn("Hierarchy sector {}: cannot resolve insertion order for {} remaining ancestors (parent_id cycle in source dataset {}); skipping them",
            sectorKey, remaining.size(), sourceDatasetKey);
          break;
        }
        for (SimpleNameCached cached : ready) {
          final String origSourceId = cached.getId();
          // resolve project parent: if our parent is in the inserted set, use the new project id; otherwise null (root)
          String projectParentId = projectParentFor(cached);

          // a project synonym identified as this accepted source taxon is promoted right here, as phase 2 would do
          // anyway. Importing a copy as well left two accepted Corallorhiza in the Archis project
          String promotedId = promoteInPlace(projectKey, cached, projectParentId, num, readNum);
          if (promotedId != null) {
            sourceToProject.put(origSourceId, promotedId);
            remaining.remove(origSourceId);
            promoted++;
            continue;
          }
          if (promotionOnly.contains(origSourceId)) {
            // nothing needs this taxon but the synonym matched to it, which could not be promoted here.
            // Phase 2 tries again and reports it
            remaining.remove(origSourceId);
            continue;
          }

          // project-side dedup: reuse an existing equivalent project node instead of importing a copy.
          // Never a usage phase 2 is about to demote - it would become a synonym of itself.
          String existing = findExistingProjectAncestor(cached, projectMatcher);
          if (existing != null && !pendingDemotes.contains(existing)) {
            sourceToProject.put(origSourceId, existing);
            remaining.remove(origSourceId);
            continue;
          }

          // SimpleNameCached doesn't carry the full Name; fetch the source Taxon (with Name) once
          // per ancestor we actually import. Cheap at this volume (hundreds at most).
          Taxon t = readTm.get(DSID.of(sourceDatasetKey, origSourceId));
          if (t == null) {
            LOG.warn("Hierarchy sector {}: source ancestor {} vanished between chain walk and copy - skipping", sectorKey, origSourceId);
            remaining.remove(origSourceId);
            continue;
          }
          // tag with sector before copying (CopyUtil propagates Taxon.sectorKey to the Name)
          t.setSectorKey(sector.getId());
          t.setSectorMode(Sector.Mode.HIERARCHY);
          // Create a fresh project-side VerbatimSource that links the new copy back to the source
          // record. The loaded value points at the source dataset's verbatim_source and would
          // violate the project's FK; we replace it with our newly minted key instead of nulling.
          VerbatimSource v = new VerbatimSource(projectKey, vsIdGen++, sector.getId(), sourceDatasetKey, origSourceId, EntityType.NAME_USAGE);
          vsm.create(v);
          t.setVerbatimSourceKey(v.getId());
          if (t.getName() != null) {
            t.getName().setSectorKey(sector.getId());
            t.getName().setSectorMode(Sector.Mode.HIERARCHY);
            t.getName().setVerbatimSourceKey(v.getId());
          }
          // copy. No extension entities; reference linkage is dropped in this phase.
          // the id the previous run gave the import of this source taxon, so nothing pointing at it dangles
          CopyUtil.copyUsage(batch, t, DSID.of(projectKey, projectParentId), user, Set.of(),
            CopyUtil.ID_GENERATOR, new TypeMaterialIds(CopyUtil.ID_GENERATOR), sn -> reuseId(origSourceId), ref -> null, refId -> null);
          matchName(batch, t.getName());

          // CopyUtil mutated t to its new project id - record mapping
          sourceToProject.put(origSourceId, t.getId());

          // attach the source identifier so future syncs can match by id
          if (sourceScope != null) {
            num.addIdentifier(DSID.of(projectKey, t.getId()), List.of(new Identifier(sourceScope, origSourceId)));
          }

          remaining.remove(origSourceId);
          state.setTaxonCount(++inserted);
          if (inserted % 1000 == 0) {
            batch.commit();
          }
        }
      }
      batch.commit();
    }
    LOG.info("Hierarchy sector {}: inserted {} taxa from source dataset {} and promoted {} project synonyms in place",
      sectorKey, inserted, sourceDatasetKey, promoted);
  }

  /**
   * Promotes a project synonym that is identified as the accepted source taxon about to be imported, and returns its
   * id to stand for that taxon. Its accepted name is usually a project usage the source has as a synonym, the inverted
   * synonymy of backend#1592 one rank up: Archis has Corallorrhiza Châtel. accepted with the id of a COL synonym, and
   * Corallorhiza as its synonym with the id of the accepted COL genus. Neither could be reused, so phase 1 imported a
   * copy of the genus, and phase 2 then promoted the project synonym all the same - two accepted genera of one name,
   * with the same copied synonyms. Phase 2 demotes the old accepted to the promoted usage instead now.
   * The parent is resolved already, as ancestors are inserted top down.
   *
   * @return the promoted project usage, or null if there is none or the move would close a cycle
   */
  private @Nullable String promoteInPlace(int projectKey, SimpleNameCached source, @Nullable String parentId,
                                          NameUsageMapper batchNum, NameUsageMapper readNum) {
    if (matchReverse == null || source.getStatus() == null || !source.getStatus().isTaxon()) return null;
    String pid = matchReverse.get(source.getId());
    if (pid == null) return null;
    TaxonomicStatus ps = projectStatuses.get(pid);
    if (ps == null || !ps.isSynonym()) return null;
    if (parentId == null && source.getParent() != null && promotionOnly.contains(source.getId())) {
      // none of its source ancestors has a project equivalent. Leave it a synonym instead of making it a root
      return null;
    }
    if (wouldCreateCycle(projectKey, pid, parentId, readNum)) {
      LOG.warn("Hierarchy sector {}: cannot promote project synonym {} for source taxon {} - new parent {} would create a cycle",
        sectorKey, pid, source.getId(), parentId);
      return null;
    }
    batchNum.updateParentAndStatus(DSID.of(projectKey, pid), parentId, source.getStatus(), user);
    projectStatuses.put(pid, source.getStatus());
    projectParents.put(pid, parentId);
    return pid;
  }

  /**
   * For every matched <em>accepted</em> project usage, walks the source classification chain
   * (immediate parent first) and rewires its {@code parent_id} to the closest ancestor that has a
   * project equivalent — either an above-genus ancestor that we just imported, or another matched
   * accepted project usage (so the existing matched genus is preferred over the imported family).
   * Updates are skipped when the new parent matches the current one or when the move would close a
   * cycle. Usages whose entire chain has no project equivalent are left untouched.
   */
  private void rewireProjectParents(int projectKey, Map<String, List<String>> sourceChainForAccepted) {
    if (sourceChainForAccepted.isEmpty()) return;
    int rewired = 0;
    int unchanged = 0;
    int unresolved = 0;
    int cycleBlocked = 0;
    try (SqlSession batch = factory.openSession(ExecutorType.BATCH, false);
         SqlSession read = factory.openSession(true)) {
      NameUsageMapper num = batch.getMapper(NameUsageMapper.class);
      NameUsageMapper readNum = read.getMapper(NameUsageMapper.class);
      for (Map.Entry<String, List<String>> e : sourceChainForAccepted.entrySet()) {
        final String projectId = e.getKey();
        String newParent = null;
        for (String ancestorSourceId : e.getValue()) {
          String resolved = resolveProjectIdForSource(ancestorSourceId);
          if (resolved != null) {
            newParent = resolved;
            break;
          }
        }
        if (newParent == null) {
          unresolved++;
          continue;
        }
        String currentParent = projectParents.get(projectId);
        if (newParent.equals(currentParent)) {
          unchanged++;
          continue;
        }
        // Two usages of this very pass can be rewired onto each other - each move looks legal on its own but
        // together they close a cycle, which then makes the ES reindex below walk it forever. Same guard the
        // other four parent writing passes use; it reads through projectParents, so it sees our own rewires.
        if (wouldCreateCycle(projectKey, projectId, newParent, readNum)) {
          LOG.warn("Hierarchy sector {}: skipping rewire of {} - new parent {} would create a cycle", sectorKey, projectId, newParent);
          cycleBlocked++;
          continue;
        }
        num.updateParentId(DSID.of(projectKey, projectId), newParent, user);
        projectParents.put(projectId, newParent);
        if (++rewired % 1000 == 0) {
          batch.commit();
        }
      }
      batch.commit();
    }
    LOG.info("Hierarchy sector {}: rewired {} accepted project usages to closest project ancestor (unchanged {}, unresolvable {}, cycle-blocked {})",
      sectorKey, rewired, unchanged, unresolved, cycleBlocked);
  }

  /**
   * Adds the source identifier to every name matched usage that was promoted to a full match, so the next run finds
   * it by id. A usage demoted to a synonym would otherwise be lost: synonyms are never name matched, and the accepted
   * it points at is deleted and imported anew. Placement-only matches gain no identifier.
   */
  private void identifyNameMatches(int projectKey, @Nullable String sourceScope) {
    if (sourceScope == null || nameMatched.isEmpty()) return;
    int written = 0;
    try (SqlSession batch = factory.openSession(ExecutorType.BATCH, false)) {
      NameUsageMapper num = batch.getMapper(NameUsageMapper.class);
      for (String projectId : nameMatched) {
        num.addIdentifier(DSID.of(projectKey, projectId), List.of(new Identifier(sourceScope, projectMatches.get(projectId))));
        if (++written % 1000 == 0) batch.commit();
      }
      batch.commit();
    }
    LOG.info("Hierarchy sector {}: added a {} identifier to {} usages matched fully by name", sectorKey, sourceScope, written);
  }

  /**
   * Rewires each name-matched project usage under the project equivalent of its source anchor (imported
   * or deduped in phase 1) and flags it with {@link Issue#MATCHING_HIGHERRANK}. Placement only — status,
   * synonymy, authorship and identifiers are untouched. Skips updates that would be a no-op or create a
   * cycle; only usages that end up correctly placed are flagged.
   */
  private void placeNameMatches(int projectKey) {
    if (namePlacements.isEmpty()) return;
    int placed = 0, unchanged = 0, unresolved = 0, cycleBlocked = 0;
    List<String> toFlag = new ArrayList<>();
    try (SqlSession batch = factory.openSession(ExecutorType.BATCH, false);
         SqlSession read = factory.openSession(true)) {
      NameUsageMapper writeNum = batch.getMapper(NameUsageMapper.class);
      NameUsageMapper readNum = read.getMapper(NameUsageMapper.class);
      int written = 0;
      for (Map.Entry<String, String> e : namePlacements.entrySet()) {
        final String projectId = e.getKey();
        final String anchor = e.getValue();
        String target = resolveProjectIdForSource(anchor);
        if (target == null) { unresolved++; continue; }
        if (target.equals(projectId)) { unresolved++; continue; } // anchor resolved to the usage itself - cannot self-nest
        String current = projectParents.get(projectId);
        if (target.equals(current)) {
          unchanged++;
          toFlag.add(projectId); // already correctly placed (idempotent re-run) - still flag
          continue;
        }
        if (wouldCreateCycle(projectKey, projectId, target, readNum)) {
          LOG.warn("Hierarchy sector {}: skipping name placement of {} - new parent {} would create a cycle", sectorKey, projectId, target);
          cycleBlocked++;
          continue;
        }
        writeNum.updateParentId(DSID.of(projectKey, projectId), target, user);
        projectParents.put(projectId, target);
        toFlag.add(projectId);
        placed++;
        if (++written % 1000 == 0) batch.commit();
      }
      batch.commit();
    }
    // flag in a separate autocommit session (read-then-write per usage); idempotent
    try (SqlSession s = factory.openSession(true)) {
      NameUsageMapper num = s.getMapper(NameUsageMapper.class);
      VerbatimSourceMapper vsm = s.getMapper(VerbatimSourceMapper.class);
      for (String projectId : toFlag) {
        flagIssue(projectKey, projectId, Issue.MATCHING_HIGHERRANK, num, vsm);
      }
    }
    LOG.info("Hierarchy sector {}: name-match placement done - placed={}, unchanged={}, unresolved={}, cycle-blocked={}",
      sectorKey, placed, unchanged, unresolved, cycleBlocked);
  }

  /**
   * Adds an issue to the usage's verbatim source, creating a sector-less
   * verbatim source if the usage has none (so {@code deleteBySector} never wipes this pre-existing
   * project data). Idempotent: the issue is only added when not already present.
   */
  private void flagIssue(int projectKey, String usageId, Issue issue, NameUsageMapper num, VerbatimSourceMapper vsm) {
    Integer vsKey = vsm.getVSKeyByUsage(DSID.of(projectKey, usageId));
    if (vsKey == null) {
      VerbatimSource v = new VerbatimSource(projectKey, vsIdGen++, null, null, null, null);
      vsm.create(v);
      num.updateVerbatimSourceKey(DSID.of(projectKey, usageId), v.getId());
      vsKey = v.getId();
    }
    VerbatimSource issuesV = vsm.getIssues(DSID.of(projectKey, vsKey));
    if (issuesV == null || issuesV.getIssues() == null || !issuesV.getIssues().contains(issue)) {
      vsm.addIssue(DSID.of(projectKey, vsKey), issue);
    }
  }

  /**
   * Phase 2: align the {@link TaxonomicStatus} of each matched project usage with the source.
   *
   * <p>Cases handled:
   * <ul>
   *   <li>both accepted: nothing to do (parent rewire happened in phase 1)</li>
   *   <li>both synonym: status copied if it differs (e.g. SYNONYM ↔ AMBIGUOUS_SYNONYM ↔ MISAPPLIED);
   *       parent_id adjusted to point at the project's representation of the source's accepted
   *       taxon when resolvable</li>
   *   <li>project accepted, source synonym: project usage demoted to the source's synonym status,
   *       parent_id rewritten to the project's representation of the source's accepted taxon, which also receives
   *       the demoted usage's synonyms and children, see {@link #moveDependents}</li>
   *   <li>project synonym, source accepted: project usage promoted to the source's accepted status,
   *       parent_id rewritten to the project's representation of the source's parent (the
   *       above-genus ancestor imported in phase 1, or another matched project usage)</li>
   * </ul>
   *
   * <p>Cases where the corresponding project usage cannot be located are logged and skipped. We
   * keep this conservative — we'd rather leave a project record alone than orphan it.
   */
  private void realignStatus() throws Exception {
    LOG.info("HierarchySync phase 2 (status realignment) for sector {}", sectorKey);
    if (projectMatches.isEmpty()) {
      LOG.info("Hierarchy sector {}: phase 2 skipped — no matches", sectorKey);
      return;
    }
    final int projectKey = sectorKey.getDatasetKey();
    int demoted = 0, promoted = 0, synonymRetargeted = 0, unchanged = 0, unresolved = 0, cycleBlocked = 0, moved = 0, followed = 0;
    // accepted usages moved to a demoted usage's accepted name whose name belongs to another genus or species
    final List<String> parentNameMismatches = new ArrayList<>();
    // source labels of the usages that could not be demoted or promoted, for the sync warnings
    final List<String> undemoted = new ArrayList<>();
    final List<String> unpromoted = new ArrayList<>();
    final Set<String> promotedIds = new HashSet<>();

    try (SqlSession session = factory.openSession(true);
         SqlSession batch = factory.openSession(ExecutorType.BATCH, false)) {
      NameUsageMapper readNum = session.getMapper(NameUsageMapper.class);
      NameUsageMapper writeNum = batch.getMapper(NameUsageMapper.class);
      int written = 0;

      // promotions first: with an inverted synonymy the accepted a demotion needs may only exist as a project
      // synonym that is about to be promoted, and the outcome must not depend on the order of the matches
      for (boolean promotePass : new boolean[]{true, false}) {
        for (Map.Entry<String, String> e : projectMatches.entrySet()) {
          final String projectId = e.getKey();
          final String sourceId = e.getValue();
          if (promotedIds.contains(projectId)) {
            continue;
          }
          TaxonomicStatus pStatus = projectStatuses.get(projectId);
          SimpleNameCached source = sourceCache.getOrLoad(sourceId, sourceLoader);
          if (source == null) {
            // source gone? skip — phase 1 would have warned earlier, no point spamming again
            continue;
          }
          TaxonomicStatus tStatus = source.getStatus();
          if (pStatus == null || tStatus == null) {
            if (!promotePass) {
              unresolved++;
            }
            continue;
          }
          if (promotePass != (pStatus.isSynonym() && tStatus.isTaxon())) {
            continue;
          }

          // both accepted -> already handled by phase 1 rewire
          if (pStatus.isTaxon() && tStatus.isTaxon()) {
            unchanged++;
            continue;
          }

          // figure out the intended project parent given the source's parent. An autonym the project lacks hands
          // its synonyms to the taxon it is folded into
          String newProjectParent = resolveProjectIdForSource(source.getParent());
          if (newProjectParent == null && foldAutonyms) {
            newProjectParent = resolveProjectIdForSource(foldedSourceId(source.getParent()));
          }

          if (pStatus.isTaxon() && tStatus.isSynonym()) {
            // accepted -> synonym (demote)
            if (newProjectParent == null) {
              LOG.warn("Hierarchy sector {}: cannot demote {} to synonym - source accepted parent {} not found in project", sectorKey, projectId, source.getParent());
              undemoted.add(source.getLabel());
              continue;
            }
            if (wouldCreateCycle(projectKey, projectId, newProjectParent, readNum)) {
              LOG.warn("Hierarchy sector {}: skipping demote of {} - new parent {} would create a cycle", sectorKey, projectId, newProjectParent);
              cycleBlocked++;
              continue;
            }
            // the accepted name of an ambiguous synonym is one of several, so its accepted children stay in the old parent
            String childrenParent = tStatus == TaxonomicStatus.AMBIGUOUS_SYNONYM
                                    ? oldParent(projectKey, projectId, readNum)
                                    : newProjectParent;
            moved += moveDependents(projectKey, projectId, newProjectParent, childrenParent, writeNum, parentNameMismatches);
            writeNum.updateParentAndStatus(DSID.of(projectKey, projectId), newProjectParent, tStatus, user);
            projectStatuses.put(projectId, tStatus);
            projectParents.put(projectId, newProjectParent);
            demoted++;
            if (++written % 1000 == 0) batch.commit();
            continue;
          }

          if (pStatus.isSynonym() && tStatus.isTaxon()) {
            // synonym -> accepted (promote). The source parent can be missing in the project, a subgenus above all:
            // phase 1 imports nothing below genus. The nearest ancestor the project has takes it then
            if (newProjectParent == null) {
              newProjectParent = nearestProjectAncestor(source);
            }
            if (newProjectParent == null) {
              LOG.warn("Hierarchy sector {}: cannot promote {} to accepted - source parent {} not found in project", sectorKey, projectId, source.getParent());
              unpromoted.add(source.getLabel());
              continue;
            }
            if (wouldCreateCycle(projectKey, projectId, newProjectParent, readNum)) {
              LOG.warn("Hierarchy sector {}: skipping promote of {} - new parent {} would create a cycle", sectorKey, projectId, newProjectParent);
              cycleBlocked++;
              continue;
            }
            writeNum.updateParentAndStatus(DSID.of(projectKey, projectId), newProjectParent, tStatus, user);
            projectStatuses.put(projectId, tStatus);
            projectParents.put(projectId, newProjectParent);
            promotedIds.add(projectId);
            promoted++;
            if (++written % 1000 == 0) batch.commit();
            continue;
          }

          // both synonym - retarget if the accepted differs, plus tweak status subtype if needed
          if (pStatus.isSynonym() && tStatus.isSynonym()) {
            if (newProjectParent != null) {
              if (wouldCreateCycle(projectKey, projectId, newProjectParent, readNum)) {
                LOG.warn("Hierarchy sector {}: skipping synonym retarget of {} - new parent {} would create a cycle", sectorKey, projectId, newProjectParent);
                cycleBlocked++;
                continue;
              }
              // even if status subtype matches, retarget the parent to the project's accepted equivalent
              writeNum.updateParentAndStatus(DSID.of(projectKey, projectId), newProjectParent, tStatus, user);
              projectStatuses.put(projectId, tStatus);
              projectParents.put(projectId, newProjectParent);
              synonymRetargeted++;
              if (++written % 1000 == 0) batch.commit();
            } else if (pStatus != tStatus) {
              // can't retarget but at least align the synonym subtype
              writeNum.updateStatus(DSID.of(projectKey, projectId), tStatus, user);
              projectStatuses.put(projectId, tStatus);
              synonymRetargeted++;
              if (++written % 1000 == 0) batch.commit();
            } else {
              unchanged++;
            }
          }
        }
      }
      // a usage sharing the source id with the one that keeps it, being the same name or its former accepted name, is the
      // same taxon: it follows that usage, promoted or retargeted by now, and hands its synonyms and children to the
      // accepted name. A synonym stays the kind of synonym it is and only changes its accepted name
      for (Map.Entry<String, String> e : sharedIdFollowers.entrySet()) {
        final String projectId = e.getKey();
        final String accepted = resolveToAccepted(e.getValue());
        if (accepted == null || accepted.equals(projectId)) {
          continue; // the usage keeping the id is still its synonym
        }
        final TaxonomicStatus status = projectStatuses.get(projectId);
        final boolean synonym = status != null && status.isSynonym();
        if (synonym && accepted.equals(projectParents.get(projectId))) {
          continue; // a synonym of that accepted name already
        }
        if (wouldCreateCycle(projectKey, projectId, accepted, readNum)) {
          LOG.warn("Hierarchy sector {}: skipping demote of {}, which shares its source id with {} - new parent {} would create a cycle",
            sectorKey, projectId, e.getValue(), accepted);
          cycleBlocked++;
          continue;
        }
        if (!synonym) {
          moved += moveDependents(projectKey, projectId, accepted, accepted, writeNum, parentNameMismatches);
        }
        final TaxonomicStatus newStatus = synonym ? status : TaxonomicStatus.SYNONYM;
        writeNum.updateParentAndStatus(DSID.of(projectKey, projectId), accepted, newStatus, user);
        projectStatuses.put(projectId, newStatus);
        projectParents.put(projectId, accepted);
        followed++;
        if (++written % 1000 == 0) batch.commit();
      }
      batch.commit();
    }
    // flag in a separate autocommit session (read-then-write per usage); idempotent
    try (SqlSession s = factory.openSession(true)) {
      NameUsageMapper num = s.getMapper(NameUsageMapper.class);
      VerbatimSourceMapper vsm = s.getMapper(VerbatimSourceMapper.class);
      for (String id : parentNameMismatches) {
        flagIssue(projectKey, id, Issue.PARENT_NAME_MISMATCH, num, vsm);
      }
    }
    warnUnresolved("demoted to a synonym", undemoted);
    warnUnresolved("promoted to accepted", unpromoted);
    LOG.info("Hierarchy sector {}: phase 2 done - demoted={}, promoted={}, synonyms retargeted/realigned={}, unchanged={}, unresolved={}, " +
        "not demoted={}, not promoted={}, cycle-blocked={}, demoted with the synonym sharing their source id={}, moved with a demoted usage={}, " +
        "of which parent name mismatches={}",
      sectorKey, demoted, promoted, synonymRetargeted, unchanged, unresolved, undemoted.size(), unpromoted.size(), cycleBlocked,
      followed, moved, parentNameMismatches.size());
  }

  /**
   * Moves the synonyms and children of a usage about to be demoted. A synonym cannot have synonyms or children of its
   * own: leaving them behind made synonyms of synonyms and accepted names under a synonym,
   * see https://github.com/CatalogueOfLife/backend/issues/1689
   * Synonyms go to the new accepted name, accepted children to {@code childrenParentId}. That is the new accepted name
   * too, unless the usage becomes an ambiguous synonym: its accepted name is then only one of the taxa the name covers,
   * and moving the order Collembola of the ambiguous synonym Entognatha into the class Protura is wrong.
   * Accepted children keep their names, so a species of the demoted genus ends up in another genus. Those are
   * collected for {@link Issue#PARENT_NAME_MISMATCH}, the same issue the release raises for them.
   *
   * <p>Reads through the batch session, which flushes its pending statements first: an earlier demotion of this run
   * may have moved usages to this one already.
   *
   * @param childrenParentId the new parent of the accepted children, null for the root
   * @return number of usages moved
   */
  private int moveDependents(int projectKey, String projectId, String newParentId, @Nullable String childrenParentId,
                             NameUsageMapper batchNum, List<String> parentNameMismatches) {
    List<NameUsageBase> dependents = batchNum.children(DSID.of(projectKey, projectId), null);
    if (dependents.isEmpty()) {
      return 0;
    }
    if (Objects.equals(newParentId, childrenParentId)) {
      batchNum.updateParentIds(projectKey, projectId, newParentId, null, user);
    }
    NameUsageBase childrenParent = null;
    for (NameUsageBase u : dependents) {
      final String parentId = u.isSynonym() ? newParentId : childrenParentId;
      if (!Objects.equals(newParentId, childrenParentId)) {
        batchNum.updateParentId(DSID.of(projectKey, u.getId()), parentId, user);
      }
      projectParents.put(u.getId(), parentId);
      if (u.isTaxon() && childrenParentId != null) {
        if (childrenParent == null) {
          childrenParent = batchNum.get(DSID.of(projectKey, childrenParentId));
        }
        if (childrenParent != null && parentNameMismatch(u.getName(), childrenParent.getName())) {
          parentNameMismatches.add(u.getId());
        }
      }
    }
    LOG.debug("Hierarchy sector {}: moved {} usages of demoted {} to {}, accepted ones to {}", sectorKey, dependents.size(),
      projectId, newParentId, childrenParentId);
    return dependents.size();
  }

  /**
   * The current parent of a project usage, from the cache or the db.
   */
  private @Nullable String oldParent(int projectKey, String projectId, NameUsageMapper readNum) {
    if (projectParents.containsKey(projectId)) {
      return projectParents.get(projectId);
    }
    NameUsageBase u = readNum.get(DSID.of(projectKey, projectId));
    String parent = u == null ? null : u.getParentId();
    projectParents.put(projectId, parent);
    return parent;
  }

  /**
   * The project usage closest above the source's parent, walking the source classification up from its grandparent.
   * The direct parent was resolved by the caller already.
   */
  private @Nullable String nearestProjectAncestor(SimpleNameCached source) {
    List<SimpleNameCached> chain;
    try {
      chain = sourceCache.getClassification(source.getId(), sourceLoader);
    } catch (NotFoundException e) {
      return null;
    }
    // the chain starts with the source itself, followed by its parent
    for (int i = 2; i < chain.size(); i++) {
      String pid = resolveProjectIdForSource(chain.get(i).getId());
      if (pid != null) {
        return pid;
      }
    }
    return null;
  }

  /**
   * Does a name below genus belong to another genus or species than its direct parent? Mirrors the release's check,
   * but only for a parent ranked genus or species - other parents are not part of the name.
   */
  @VisibleForTesting
  static boolean parentNameMismatch(Name n, Name parent) {
    if (n == null || parent == null || !n.isParsed() || !parent.isParsed() || n.getGenus() == null) return false;
    if (parent.getRank() == Rank.GENUS) {
      return !Objects.equals(n.getGenus(), ObjectUtils.coalesce(parent.getUninomial(), parent.getGenus()));
    }
    if (parent.getRank() == Rank.SPECIES && n.getRank() != null && n.getRank().isInfraspecific()) {
      return !Objects.equals(n.getGenus(), parent.getGenus()) || !Objects.equals(n.getSpecificEpithet(), parent.getSpecificEpithet());
    }
    return false;
  }

  /**
   * Adds a single warning to the sync for all usages phase 2 could not realign, with a few example names.
   */
  private void warnUnresolved(String action, List<String> sourceLabels) {
    if (!sourceLabels.isEmpty()) {
      state.addWarning(String.format("%d usages could not be %s, as their parent in source dataset %d has no equivalent in the project, e.g. %s",
        sourceLabels.size(), action, sourceDatasetKey, String.join("; ", sourceLabels.subList(0, Math.min(5, sourceLabels.size())))));
    }
  }

  /**
   * Returns the project usage id corresponding to a source usage id, by checking (a) the ancestors
   * imported in phase 1 and (b) the existing matched project usages. When a matchReverse hit is a
   * project synonym we walk its in-project {@code parent_id} chain (bounded by
   * {@link #MAX_WALK_DEPTH}) to find the accepted taxon it belongs to — a {@code parent_id} must
   * point at an accepted, and a project synonym carrying a source accepted's identifier is the
   * common case in COL data. Returns {@code null} if no project equivalent (or no reachable
   * accepted) is known.
   */
  private @Nullable String resolveProjectIdForSource(@Nullable String sourceId) {
    if (sourceId == null) return null;
    String pid = sourceToProject.get(sourceId);
    if (pid != null) return pid;
    if (matchReverse == null) {
      buildMatchReverse();
    }
    String matched = matchReverse.get(sourceId);
    if (matched == null) return null;
    return resolveToAccepted(matched);
  }

  /**
   * Defensive cycle guard for phase 2 parent updates. Returns true if setting
   * {@code projectId.parent_id = newParent} would close a cycle on {@code projectId} — either a
   * self-loop or a chain that walks back to {@code projectId} within {@link #MAX_WALK_DEPTH} hops.
   * Walks via the {@link #projectParents} cache and falls back to {@code NameUsageMapper.get} for
   * intermediate ancestors not yet cached, populating the cache as it goes.
   */
  private boolean wouldCreateCycle(int projectKey, String projectId, @Nullable String newParent, NameUsageMapper readNum) {
    if (newParent == null) return false;
    if (newParent.equals(projectId)) return true;
    Set<String> seen = new HashSet<>();
    String current = newParent;
    for (int i = 0; i < MAX_WALK_DEPTH; i++) {
      if (current == null) return false;
      if (current.equals(projectId)) return true;
      if (!seen.add(current)) return false; // pre-existing cycle that doesn't include projectId
      String parent;
      if (projectParents.containsKey(current)) {
        parent = projectParents.get(current);
      } else {
        NameUsageBase u = readNum.get(DSID.of(projectKey, current));
        if (u == null) return false;
        parent = u.getParentId();
        projectParents.put(current, parent);
      }
      current = parent;
    }
    return false;
  }

  /**
   * If {@code projectId} is (cached as) an accepted taxon, returns it. Otherwise walks
   * {@link #projectParents} up to {@link #MAX_WALK_DEPTH} hops looking for an accepted ancestor.
   * Unmatched ancestors that aren't in {@link #projectStatuses} are trusted as accepted (the
   * {@code parent_id} of a synonym in the project should always point at an accepted taxon by the
   * data model). Returns {@code null} on cycles or when the walk runs out of cached parents.
   */
  private @Nullable String resolveToAccepted(String projectId) {
    TaxonomicStatus st = projectStatuses.get(projectId);
    if (st == null || st.isTaxon()) {
      // not a known synonym in our match cache — trust it's accepted (data model invariant)
      return projectId;
    }
    Set<String> seen = new HashSet<>();
    String current = projectId;
    for (int i = 0; i < MAX_WALK_DEPTH; i++) {
      if (!seen.add(current)) return null; // cycle in pre-existing data
      String parent = projectParents.get(current);
      if (parent == null) return null; // walked off the cached chain
      TaxonomicStatus parentStatus = projectStatuses.get(parent);
      if (parentStatus == null || parentStatus.isTaxon()) {
        // either an unmatched usage (trusted accepted by invariant) or an accepted match
        return parent;
      }
      current = parent;
    }
    return null;
  }

  /**
   * Phase 3: for every project taxon that ends up accepted and matched to the source — i.e. the
   * higher taxa imported in phase 1 plus any matched project usage that is currently accepted
   * after phase 2 — copies the source's synonyms into the project, attached to the project's
   * accepted taxon and tagged with this sector's key. The synonyms of one source taxon are copied once.
   *
   * <p>Synonyms whose source id is already mapped to a project usage (either via an existing
   * matched project usage or via an imported ancestor) are skipped to avoid creating duplicates.
   *
   * <p>Pre-existing project synonyms of the same accepted taxa are not touched: they don't carry
   * this sector's key, so {@code deleteBySector} will leave them alone on re-runs.
   */
  private void copySynonymies() throws Exception {
    LOG.info("HierarchySync phase 3 (synonymy copy) for sector {}", sectorKey);
    if (projectMatches.isEmpty() && sourceToProject.isEmpty()) {
      LOG.info("Hierarchy sector {}: phase 3 skipped — no matches/ancestors", sectorKey);
      return;
    }

    final int projectKey = sectorKey.getDatasetKey();
    final String sourceScope = scopeResolver != null ? scopeResolver.resolve(sourceDatasetKey) : null;

    // Build the universe of (projectAcceptedId -> sourceAcceptedId) pairs:
    //   (a) every ancestor imported in phase 1 — all accepted by construction
    //   (b) every matched project usage whose status (after phase 2) is accepted
    Map<String, String> acceptedPairs = new LinkedHashMap<>();
    for (Map.Entry<String, String> e : sourceToProject.entrySet()) {
      acceptedPairs.put(e.getValue(), e.getKey());
    }
    for (Map.Entry<String, String> e : projectMatches.entrySet()) {
      TaxonomicStatus s = projectStatuses.get(e.getKey());
      if (s != null && s.isTaxon()) {
        acceptedPairs.putIfAbsent(e.getKey(), e.getValue());
      }
    }
    if (acceptedPairs.isEmpty()) {
      LOG.info("Hierarchy sector {}: phase 3 has no accepted matches to enrich", sectorKey);
      return;
    }

    // source ids that are already represented in the project — skip them when copying synonyms
    Set<String> alreadyMappedSourceIds = new HashSet<>(projectMatches.size() + sourceToProject.size());
    alreadyMappedSourceIds.addAll(projectMatches.values());
    alreadyMappedSourceIds.addAll(sourceToProject.keySet());

    int copied = 0;
    int skipped = 0;
    int sameName = 0;
    int folded = 0;
    // a source taxon stands for one project taxon only. A second one is a duplicate, and copying the synonyms to it too
    // only adds more of them
    final Set<String> copiedSources = new HashSet<>();
    final List<String> duplicates = new ArrayList<>();
    try (SqlSession readSession = factory.openSession(true);
         SqlSession batch = factory.openSession(ExecutorType.BATCH, false)) {
      SynonymMapper readSyn = readSession.getMapper(SynonymMapper.class);
      NameUsageMapper readNum = readSession.getMapper(NameUsageMapper.class);
      NameUsageMapper writeNum = batch.getMapper(NameUsageMapper.class);
      VerbatimSourceMapper vsm = batch.getMapper(VerbatimSourceMapper.class);

      for (Map.Entry<String, String> pair : acceptedPairs.entrySet()) {
        final String projectAcceptedId = pair.getKey();
        final String sourceAcceptedId = pair.getValue();
        if (!copiedSources.add(sourceAcceptedId)) {
          duplicates.add(projectAcceptedId);
          continue;
        }

        List<Synonym> synonyms = new ArrayList<>(readSyn.listByTaxon(DSID.of(sourceDatasetKey, sourceAcceptedId)));
        // the synonyms of the autonyms folded into the taxon follow its own
        final int ownSynonyms = synonyms.size();
        if (foldAutonyms) {
          addFoldedSynonyms(sourceAcceptedId, readNum, readSyn, synonyms, 0);
          folded += synonyms.size() - ownSynonyms;
        }
        List<NameUsageBase> projectNames = null; // the project accepted and its synonyms, loaded on demand
        // the synonyms copied to the taxon so far. Two autonyms, or an autonym and its species, can share a synonym
        final List<NameUsageBase> copiedHere = new ArrayList<>();
        for (int i = 0; i < synonyms.size(); i++) {
          final Synonym syn = synonyms.get(i);
          if (alreadyMappedSourceIds.contains(syn.getId())) {
            skipped++;
            continue;
          }
          if (projectNames == null) {
            projectNames = new ArrayList<>(readSyn.listByTaxon(DSID.of(projectKey, projectAcceptedId)));
            NameUsageBase acc = readNum.get(DSID.of(projectKey, projectAcceptedId));
            if (acc != null) projectNames.add(acc);
          }
          if (projectNames.stream().anyMatch(pu -> sameName(pu, syn))
              || i >= ownSynonyms && copiedHere.stream().anyMatch(pu -> sameName(pu, syn))) {
            sameName++;
            continue;
          }
          final String origSourceId = syn.getId();

          // tag with sector before copying (CopyUtil propagates Taxon/Synonym.sectorKey to the Name)
          syn.setSectorKey(sector.getId());
          syn.setSectorMode(Sector.Mode.HIERARCHY);
          // Create a fresh project-side VerbatimSource that links the new copy back to the source
          // synonym, replacing the loaded value which points at the source dataset's verbatim_source.
          VerbatimSource v = new VerbatimSource(projectKey, vsIdGen++, sector.getId(), sourceDatasetKey, origSourceId, EntityType.NAME_USAGE);
          vsm.create(v);
          syn.setVerbatimSourceKey(v.getId());
          if (syn.getName() != null) {
            syn.getName().setSectorKey(sector.getId());
            syn.getName().setSectorMode(Sector.Mode.HIERARCHY);
            syn.getName().setVerbatimSourceKey(v.getId());
          }
          // copy. parent = the project's accepted taxon. No extension entities; reference linkage dropped.
          // The synonym keeps the id the previous run gave it.
          CopyUtil.copyUsage(batch, syn, DSID.of(projectKey, projectAcceptedId), user, Set.of(),
            CopyUtil.ID_GENERATOR, new TypeMaterialIds(CopyUtil.ID_GENERATOR), sn -> reuseId(origSourceId), ref -> null, refId -> null);
          matchName(batch, syn.getName());

          if (sourceScope != null) {
            writeNum.addIdentifier(DSID.of(projectKey, syn.getId()), List.of(new Identifier(sourceScope, origSourceId)));
          }
          copiedHere.add(syn);
          state.setSynonymCount(++copied);
          if (copied % 1000 == 0) batch.commit();
        }
      }
      batch.commit();
    }
    if (!duplicates.isEmpty()) {
      LOG.warn("Hierarchy sector {}: {} project taxa stand for a source taxon another project taxon stands for already, " +
        "their synonyms were not copied again, e.g. {}", sectorKey, duplicates.size(), duplicates.subList(0, Math.min(5, duplicates.size())));
    }
    LOG.info("Hierarchy sector {}: phase 3 done — copied {} synonyms across {} accepted taxa (skipped {} already represented in the project, {} by the same name). " +
        "{} source synonyms belong to autonyms folded into their species", sectorKey, copied, acceptedPairs.size(), skipped, sameName, folded);
  }

  /**
   * Adds the synonyms of the autonyms below a source species, or below an infraspecific taxon, that are folded into it,
   * nested autonyms included, see {@link #foldable}. Only an autonym the project does not have is folded.
   */
  private void addFoldedSynonyms(String sourceId, NameUsageMapper readNum, SynonymMapper readSyn, List<Synonym> synonyms, int depth) {
    if (depth >= MAX_WALK_DEPTH) return;
    SimpleNameCached src;
    try {
      src = sourceCache.getOrLoad(sourceId, sourceLoader);
    } catch (NotFoundException e) {
      return;
    }
    if (src == null || src.getRank() == null || !(src.getRank() == Rank.SPECIES || src.getRank().isInfraspecific())) return;
    for (NameUsageBase child : readNum.children(DSID.of(sourceDatasetKey, sourceId), null)) {
      Name n = child.getName();
      if (n == null) continue;
      autonyms.putIfAbsent(child.getId(), n.isAutonym());
      if (foldable(child.getId(), child.getStatus(), n.getRank())) {
        synonyms.addAll(readSyn.listByTaxon(DSID.of(sourceDatasetKey, child.getId())));
        addFoldedSynonyms(child.getId(), readNum, readSyn, synonyms, depth + 1);
      }
    }
  }

  /**
   * Is a source synonym the same name as a project usage it would be copied next to? The source id alone does not tell:
   * a project name demoted by phase 2 is matched to one source synonym and can share its name with another one, like
   * Chlamys opercularis next to Chlamys (Aequipecten) opercularis, see https://github.com/CatalogueOfLife/backend/issues/1594
   * Only an equal or a missing authorship makes two names the same - the project name usually only gains its
   * authorship in phase 4. A probable difference keeps them apart, and so does a probable equality: Aus bus Mill. and
   * Aus bus (Mill.) Smith are often both names in their own right.
   */
  private boolean sameName(NameUsageBase pu, Synonym syn) {
    Name pn = pu.getName();
    Name sn = syn.getName();
    if (pn == null || sn == null || !Objects.equals(pn.getScientificName(), sn.getScientificName())) return false;
    if (pn.getRank() != sn.getRank() && ranked(pn.getRank()) && ranked(sn.getRank())) return false;
    if ((pu.getStatus() == TaxonomicStatus.MISAPPLIED) != (syn.getStatus() == TaxonomicStatus.MISAPPLIED)) return false;
    var eq = authComp.compare(pn, sn);
    return eq == Equality.EQUAL || eq == Equality.UNKNOWN;
  }

  private static boolean ranked(@Nullable Rank rank) {
    return rank != null && rank.notOtherOrUnranked();
  }

  /**
   * Gives the identified project names above genus the rank of the source. The rank of a higher taxon is classification,
   * which is what the hierarchy sector is for: Archis kept Actinopterygii a class inside the class Osteichthyes, while COL
   * has the gigaclass Actinopterygii in the parvphylum Osteichthyes, see https://github.com/CatalogueOfLife/backend/issues/1720
   * Only a definite source rank above genus is taken, and only onto a project name ranked above genus, an uncertain
   * supra-generic rank included, or without a rank. Genus and below keep the rank the project gives them. The source is
   * recorded as a secondary source of {@link InfoGroup#RANK}. Like the authorship the rank stays when the sector is
   * deleted, and a sync of the sector the name comes from sets its own rank again until this sector is synced next.
   */
  private void alignHigherRanks() {
    LOG.info("HierarchySync phase 4 (ranks above genus) for sector {}", sectorKey);
    if (projectMatches.isEmpty()) return;
    final int projectKey = sectorKey.getDatasetKey();
    int updated = 0;
    try (SqlSession read = factory.openSession(true);
         SqlSession batch = factory.openSession(ExecutorType.BATCH, false)) {
      NameMapper readNm = read.getMapper(NameMapper.class);
      NameMapper writeNm = batch.getMapper(NameMapper.class);
      VerbatimSourceMapper readVsm = read.getMapper(VerbatimSourceMapper.class);
      VerbatimSourceMapper writeVsm = batch.getMapper(VerbatimSourceMapper.class);
      for (Map.Entry<String, String> e : projectMatches.entrySet()) {
        final String projectId = e.getKey();
        final String sourceId = e.getValue();
        Rank pr = projectRanks.get(projectId);
        if (pr != null && !pr.otherOrUnranked() && !pr.isSuprageneric()) continue;
        SimpleNameCached src;
        try {
          src = sourceCache.getOrLoad(sourceId, sourceLoader);
        } catch (NotFoundException nfe) {
          continue;
        }
        Rank sr = src == null ? null : src.getRank();
        if (sr == null || sr.isUncomparable() || !sr.isSuprageneric() || sr == pr) continue;
        Name pn = readNm.getByUsage(projectKey, projectId);
        if (pn == null || pn.getRank() == sr) continue;
        pn.setRank(sr);
        pn.applyUser(user);
        DSID<Integer> vsKey = nameVerbatimSourceKey(projectKey, projectId, pn, readVsm, writeVsm);
        writeVsm.insertSources(vsKey, DSID.of(sourceDatasetKey, sourceId), Set.of(InfoGroup.RANK));
        writeNm.update(pn);
        projectRanks.put(projectId, sr);
        if (++updated % 1000 == 0) batch.commit();
      }
      batch.commit();
    }
    LOG.info("Hierarchy sector {}: gave {} project names above genus the rank of the source", sectorKey, updated);
  }

  /**
   * Phase 4: enrich the authorship of matched existing project names from the hierarchy source.
   *
   * <p>For every matched project usage (regardless of taxonomic status) the source's name is loaded
   * and, if it carries an authorship, copied onto the existing project name according to the sector's
   * {@link Sector#getAuthorshipUpdate()} setting: {@code MISSING} only fills names that lack an
   * authorship, {@code ALWAYS} overwrites whenever the source has one, {@code NONE} skips the whole
   * phase. The source of the authorship is recorded as a secondary source of
   * {@link InfoGroup#AUTHORSHIP} on the project name's verbatim source so the provenance is tracked
   * and the update stays idempotent across re-runs.
   *
   * <p>The matched names are pre-existing project data not tagged with this sector, so they survive
   * {@code deleteBySector}. Any verbatim source we create here for them is therefore left untagged
   * (no sector link) and the {@code AUTHORSHIP} secondary source is simply re-pointed on every run.
   */
  private void enrichAuthorship() {
    final Sector.AuthorshipUpdate mode = sector.getSettings().getAuthorshipUpdate();
    LOG.info("HierarchySync phase 4 (authorship enrichment, mode={}) for sector {}", mode, sectorKey);
    if (mode == null || mode == Sector.AuthorshipUpdate.NONE) {
      LOG.info("Hierarchy sector {}: phase 4 skipped — authorshipUpdate={}", sectorKey, mode);
      return;
    }
    if (projectMatches.isEmpty()) {
      LOG.info("Hierarchy sector {}: phase 4 skipped — no matches", sectorKey);
      return;
    }
    final int projectKey = sectorKey.getDatasetKey();
    int updated = 0, skipped = 0, missingSource = 0;
    try (SqlSession read = factory.openSession(true);
         SqlSession batch = factory.openSession(ExecutorType.BATCH, false)) {
      NameMapper readNm = read.getMapper(NameMapper.class);
      NameMapper writeNm = batch.getMapper(NameMapper.class);
      VerbatimSourceMapper readVsm = read.getMapper(VerbatimSourceMapper.class);
      VerbatimSourceMapper writeVsm = batch.getMapper(VerbatimSourceMapper.class);
      int written = 0;
      for (Map.Entry<String, String> e : projectMatches.entrySet()) {
        final String projectId = e.getKey();
        final String sourceId = e.getValue();
        Name src = readNm.getByUsage(sourceDatasetKey, sourceId);
        if (src == null || !src.hasAuthorship()) {
          missingSource++;
          continue;
        }
        Name pn = readNm.getByUsage(projectKey, projectId);
        if (pn == null) {
          skipped++;
          continue;
        }
        if (mode == Sector.AuthorshipUpdate.MISSING && pn.hasAuthorship()) {
          skipped++;
          continue;
        }
        // nothing to do if the authorship is already identical
        if (Objects.equals(pn.getAuthorship(), src.getAuthorship())
            && Objects.equals(pn.getCombinationAuthorship(), src.getCombinationAuthorship())
            && Objects.equals(pn.getBasionymAuthorship(), src.getBasionymAuthorship())) {
          skipped++;
          continue;
        }
        // copy the authorship from the source name
        if (src.hasParsedAuthorship()) {
          pn.setCombinationAuthorship(src.getCombinationAuthorship());
          pn.setBasionymAuthorship(src.getBasionymAuthorship());
          pn.rebuildAuthorship(); // rebuilds the cached authorship string from the parsed parts (parsed names only)
        } else {
          // source only carries an unparsed authorship string - copy it verbatim
          pn.setAuthorship(src.getAuthorship());
        }
        pn.applyUser(user);

        // make sure the project name has a verbatim source to attach the secondary source to
        DSID<Integer> vsKey = nameVerbatimSourceKey(projectKey, projectId, pn, readVsm, writeVsm);
        writeVsm.insertSources(vsKey, DSID.of(sourceDatasetKey, sourceId), Set.of(InfoGroup.AUTHORSHIP));
        writeNm.update(pn);
        updated++;
        if (++written % 1000 == 0) batch.commit();
      }
      batch.commit();
    }
    LOG.info("Hierarchy sector {}: phase 4 done — updated authorship of {} names (skipped {}, source w/o authorship {})",
      sectorKey, updated, skipped, missingSource);
  }

  /**
   * Returns the verbatim source key to attach secondary sources to for the given project name,
   * reusing the name's existing verbatim source, otherwise the usage's, otherwise creating a fresh
   * sector-less verbatim source record. A sector-less record is used on purpose: the matched name is
   * pre-existing project data and must not be wiped by {@code deleteBySector} on a re-run. When a key
   * is resolved or created it is set on the name instance so the subsequent {@link NameMapper#update}
   * persists the link.
   */
  private DSID<Integer> nameVerbatimSourceKey(int projectKey, String projectUsageId, Name pn,
                                              VerbatimSourceMapper readVsm, VerbatimSourceMapper writeVsm) {
    if (pn.getVerbatimSourceKey() != null) {
      return DSID.of(projectKey, pn.getVerbatimSourceKey());
    }
    Integer uvsKey = readVsm.getVSKeyByUsage(DSID.of(projectKey, projectUsageId));
    if (uvsKey != null) {
      pn.setVerbatimSourceKey(uvsKey);
      return DSID.of(projectKey, uvsKey);
    }
    VerbatimSource v = new VerbatimSource(projectKey, vsIdGen++, null, null, null, null);
    writeVsm.create(v);
    pn.setVerbatimSourceKey(v.getId());
    return DSID.of(projectKey, v.getId());
  }

  /**
   * Reads what the previous run imported before {@link #deleteOld()} removes it: the project id of every import by its
   * source id, so the import of the same source taxon gets it back. Every import carries a verbatim source with its
   * source id, so this does not depend on an identifier scope.
   */
  private void readPreviousImports() {
    final Map<Integer, String> sourceIdsByVSKey = new HashMap<>();
    // autoCommit=false keeps the cursors alive, see discoverMatches
    try (SqlSession session = factory.openSession(false)) {
      try (Cursor<VerbatimSource> cursor = session.getMapper(VerbatimSourceMapper.class).processSector(sector)) {
        for (VerbatimSource v : cursor) {
          if (v.getSourceId() != null) {
            sourceIdsByVSKey.put(v.getId(), v.getSourceId());
          }
        }
      }
      try (Cursor<SimpleNameVerbatim> cursor = session.getMapper(NameUsageMapper.class).processSectorSimple(sector)) {
        for (SimpleNameVerbatim u : cursor) {
          String sourceId = u.getVerbatimSourceKey() == null ? null : sourceIdsByVSKey.get(u.getVerbatimSourceKey());
          if (sourceId != null) {
            previousIds.putIfAbsent(sourceId, u.getId());
            previousSourceIds.put(u.getId(), sourceId);
          }
        }
      }
    } catch (java.io.IOException e) {
      throw new RuntimeException("Failed to read the previous imports of hierarchy sector " + sectorKey, e);
    }
    LOG.info("Hierarchy sector {}: read {} previous imports", sectorKey, previousIds.size());
  }

  /**
   * Attaches the entities taken off the previous imports to whatever represents their source taxon now: the
   * re-import - under its old id - or an existing project usage it was deduplicated against. Entities whose source
   * taxon was not imported again are dropped with a warning; a merge sector brings its own back on its next sync.
   * Idempotent, every entity is attached at most once.
   *
   * @param deleted true if the previous imports were deleted, otherwise the entities go back where they were
   */
  private void reattachForeignEntities(boolean deleted) {
    if (foreignEntities == null) return;
    int before = foreignEntities.getDropped();
    if (deleted) {
      foreignEntities.reattach(sourceToProject::get);
    } else {
      foreignEntities.restore();
    }
    int dropped = foreignEntities.getDropped() - before;
    if (dropped > 0) {
      LOG.warn("Hierarchy sector {}: dropped {} entities of other sectors whose taxon is no longer imported", sectorKey, dropped);
      state.addWarning(String.format("%d entities of other sectors were dropped, as their taxon is no longer imported", dropped));
    }
  }

  /**
   * Matches a name the sync just copied into the project to the names index and stores the match, tagged with the
   * sector so the next run's deleteOld() removes it with the name. A release only gives usages with a names index
   * match a stable id: every import of a hierarchy sector kept its random project id in the EEA releases (data#1885).
   * Empty matches are never stored, so a name without one is picked up by a later rematch.
   */
  private void matchName(SqlSession batch, Name n) {
    var m = nameIndex.match(n, true, false);
    n.setNamesIndexId(m.getNidx());
    if (m.getNidx() != null) {
      batch.getMapper(NameMatchMapper.class).create(n, sector.getId(), m.getNidx());
    }
  }

  /**
   * @return the id the previous run gave the import of this source taxon - handed out once - or a new one
   */
  private String reuseId(String sourceId) {
    String id = previousIds.remove(sourceId);
    return id != null ? id : CopyUtil.ID_GENERATOR.get();
  }

  /**
   * Moves the usages of the project whose parent no longer exists to the root and flags them, see
   * {@link TreeRepair#fixMissingParents}. Whatever pointed at an import whose source taxon is gone dangles otherwise -
   * or at every import, when the sync failed after deleting them. Covers the whole project, so it also catches what
   * other syncs left behind.
   */
  private void repairDanglingParents() {
    try (SqlSession session = factory.openSession(false)) {
      List<String> repaired = TreeRepair.fixMissingParents(session, sectorKey.getDatasetKey(), null, user);
      session.commit();
      if (!repaired.isEmpty()) {
        state.addWarning(String.format("%d usages pointed at a parent that no longer exists and were moved to the root, e.g. %s",
          repaired.size(), String.join(", ", repaired.subList(0, Math.min(5, repaired.size())))));
      }
    }
  }

  /**
   * Wipes records produced by a previous run of this sector via the standard
   * {@link SectorProcessable} contract.
   */
  private void deleteOld() {
    try (SqlSession session = factory.openSession(true)) {
      for (Class<? extends SectorProcessable<?>> m : SectorProcessable.MAPPERS) {
        int count = session.getMapper(m).deleteBySector(sector);
        LOG.info("Deleted {} existing {}s from hierarchy sector {}", count, m.getSimpleName().replaceAll("Mapper", ""), sector);
      }
    }
  }

  public int getSourceDatasetKey() {
    return sourceDatasetKey;
  }
}
