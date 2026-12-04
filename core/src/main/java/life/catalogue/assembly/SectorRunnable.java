package life.catalogue.assembly;

import life.catalogue.api.event.DatasetDataChanged;
import life.catalogue.api.exception.NotFoundException;
import life.catalogue.api.model.*;
import life.catalogue.api.search.DecisionSearchRequest;
import life.catalogue.api.vocab.*;
import life.catalogue.common.util.LoggingUtils;
import life.catalogue.concurrent.BackgroundJob;
import life.catalogue.api.vocab.JobLane;
import life.catalogue.dao.DatasetInfoCache;
import life.catalogue.dao.JobDao;
import life.catalogue.dao.SectorDao;
import life.catalogue.dao.SectorImportDao;
import life.catalogue.dao.SectorSettingsResolver;
import life.catalogue.dao.SettingsCompliance;
import life.catalogue.db.PgUtils;
import life.catalogue.db.mapper.*;
import life.catalogue.es.indexing.NameUsageIndexService;
import life.catalogue.event.EventBroker;

import java.time.LocalDateTime;
import java.util.*;

import javax.annotation.Nullable;

import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.commons.lang3.time.DurationFormatUtils;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

abstract class SectorRunnable extends BackgroundJob {
  private static final Logger LOG = LoggerFactory.getLogger(SectorRunnable.class);

  protected final DSID<Integer> sectorKey;
  protected final int subjectDatasetKey;
  protected Sector sector;
  // the settings the sync uses and the level each comes from, resolved when the sector is loaded
  protected EffectiveSectorSettings settings;
  final boolean validateSector;
  final SqlSessionFactory factory;
  final NameUsageIndexService indexService;
  final SectorDao dao;
  final SectorImportDao sid;
  // maps keyed on taxon ids from this sector
  final Map<String, EditorialDecision> decisions = new HashMap<>();
  List<Sector> childSectors;
  private final EventBroker bus;
  private final @Nullable SyncCounter counter;
  final int user;
  final SectorImport state;
  final boolean updateSectorAttemptOnSuccess;
  /**
   * Set once this job has deleted the sectors previous content, so a later failure knows the project no
   * longer holds what the last successful attempt measured. See {@link #pinFailedAttempt()}.
   */
  private volatile boolean dataDestroyed;

  /**
   * @throws IllegalArgumentException if the sector key is not of PROJECT origin
   */
  SectorRunnable(DSID<Integer> sectorKey, boolean validateSector, SqlSessionFactory factory,
                 NameUsageIndexService indexService, SectorDao dao, SectorImportDao sid, EventBroker bus,
                 @Nullable SyncCounter counter, boolean updateSectorAttemptOnSuccess, int user) throws IllegalArgumentException {
    super(user);
    // make sure the sector is a project sector, not from a release
    if (sectorKey.getDatasetKey() == null || !DatasetInfoCache.CACHE.info(sectorKey.getDatasetKey()).isProject()) {
      throw new IllegalArgumentException("Sector required to be a project dataset key");
    }
    this.updateSectorAttemptOnSuccess = updateSectorAttemptOnSuccess;
    this.user = user;
    this.bus = bus;
    this.counter = counter;
    this.validateSector = validateSector;
    this.factory = factory;
    this.indexService = indexService;
    this.dao = dao;
    this.sid = sid;
    this.sectorKey = sectorKey;

    // create new sync metrics instance
    state = new SectorImport();
    state.setSectorKey(sectorKey.getId());
    state.setDatasetKey(sectorKey.getDatasetKey());
    state.setJobKey(getKey());
    state.setJob(getJobName());
    state.setCreatedBy(user);

    // check for existence and datasetKey - we will load the real thing for processing only when we get executed!
    sector = loadSectorAndUpdateDatasetImport(false);
    subjectDatasetKey = sector.getSubjectDatasetKey();
    try (SqlSession session = factory.openSession(true)) {
      // make sure we can execute this runnable of the given sector, e.g. block accidental changes to immutable releases
      Dataset targetDS = session.getMapper(DatasetMapper.class).get(sectorKey.getDatasetKey());
      allowedToRun(targetDS, session) ;

      if (validateSector) {
        // we throw exceptions early when people try to combine incompatible data
        Dataset source = session.getMapper(DatasetMapper.class).get(subjectDatasetKey);
        if (!License.isCompatible(source.getLicense(), targetDS.getLicense())) {
          LOG.warn("Source license {} of {} is not compatible with license {} of project {}", source.getLicense(), sector, targetDS.getLicense(), sectorKey.getDatasetKey());
          throw new IllegalArgumentException("Source license " +source.getLicense()+ " of " + sector + " is not compatible with license " +targetDS.getLicense()+ " of project " + sectorKey.getDatasetKey());
        }
      }
      // finally create the sync metrics record with a new attempt
      session.getMapper(SectorImportMapper.class).create(state);
    }
  }

  @Override
  public JobLane getLane() {
    return JobLane.SYNC;
  }

  /**
   * Serialize all sector jobs by their project, so only one sector of the same project is ever synced at a time
   * while sectors of different projects may run in parallel.
   */
  @Override
  public Object getSerialBy() {
    return sectorKey.getDatasetKey();
  }

  @Override
  public Integer datasetKey() {
    return sectorKey.getDatasetKey();
  }

  @Override
  public Integer sectorKey() {
    return sectorKey.getId();
  }

  /**
   * Unlike an import or a release a sync creates its metrics record in the constructor,
   * so the attempt is already known when the job row is first inserted.
   */
  @Override
  public Integer attempt() {
    return state == null || state.getAttempt() <= 0 ? null : state.getAttempt();
  }

  @Override
  public Object getParams() {
    return new SyncParams(sectorKey.getDatasetKey(), sectorKey.getId(), subjectDatasetKey);
  }

  public record SyncParams(int datasetKey, int sectorKey, int subjectDatasetKey) {
  }

  /**
   * There can only be a single job for the same sector queued or running.
   */
  @Override
  public boolean isDuplicate(BackgroundJob other) {
    return other instanceof SectorRunnable && ((SectorRunnable) other).sectorKey.equals(this.sectorKey);
  }

  /**
   * Make sure this sector is ok to be executed on the given dataset
   * @throws IllegalArgumentException if this is not the case
   */
  protected void allowedToRun(Dataset targetDS, SqlSession session) throws IllegalArgumentException {
    // make sure the target dataset is a PROJECT or XRELEASE
    if (targetDS.getOrigin() != DatasetOrigin.PROJECT && targetDS.getOrigin() != DatasetOrigin.XRELEASE) {
      throw new IllegalArgumentException("Cannot run a " + getClass().getSimpleName() + " against a " + targetDS.getOrigin() + " dataset");
    }
  }

  public Map<String, EditorialDecision> getDecisions() {
    return decisions;
  }

  /**
   * Runs the job directly on the callers thread through the full background job lifecycle,
   * but outside of the job executor and without notifications.
   * If a job dao is given a job record is persisted as usual, so the sector_import metrics can join their status.
   * Exceptions are not propagated - inspect getStatus() or getState() for the outcome.
   * Used by the XRelease to merge sectors inside the running release job itself.
   * The sync logs into the job log of the calling job, so the release log keeps its merges.
   */
  public void runEmbedded(@Nullable JobDao jobDao) {
    logToCallerJob = true;
    if (jobDao != null) {
      jobDao.create(this);
      setPersister(jobDao::update);
    }
    run();
  }

  @Override
  public void execute() throws Exception {
    try {
      LoggingUtils.setSourceMDC(subjectDatasetKey);
      LoggingUtils.setSectorMDC(sectorKey, state.getAttempt());
      state.setStarted(LocalDateTime.now());
      updateState(ImportState.PREPARING);
      LOG.info("Start {} for sector {}", this.getClass().getSimpleName(), sectorKey);
      init();

      doWork();

      updateState(ImportState.ANALYZING);
      LOG.info("Build metrics for sector {}", sectorKey);
      doMetrics();

      updateState(ImportState.INDEXING);
      LOG.info("Update search index for sector {}", sectorKey);
      updateSearchIndex();

      LOG.info("Completed {} for sector {} with {} names and {} usages", this.getClass().getSimpleName(), sectorKey, state.getNameCount(), state.getUsagesCount());
      bus.publish(new DatasetDataChanged(sectorKey.getDatasetKey(), user));
      if (updateSectorAttemptOnSuccess) {
        // update sector with latest attempt on success if subclass requested it
        try (SqlSession session = factory.openSession(true)) {
          session.getMapper(SectorMapper.class).updateLastSync(sectorKey, state.getAttempt());
        }
      }

    } catch (InterruptedException e) {
      LOG.warn("Interrupted {}", this, e);
      pinFailedAttempt();
      throw e;

    } catch (Exception e) {
      LOG.error("Failed {}", this, e);
      state.setError(ExceptionUtils.getRootCauseMessage(e));
      pinFailedAttempt();
      throw e;

    } finally {
      state.setFinished(LocalDateTime.now());
      // persist sector import
      try (SqlSession session = factory.openSession(true)) {
        session.getMapper(SectorImportMapper.class).update(state);
      }
      LOG.info("{} took {}", getClass().getSimpleName(), DurationFormatUtils.formatDuration(state.getDuration(), "HH:mm:ss"));
      LoggingUtils.removeSourceMDC();
      LoggingUtils.removeSectorMDC();
    }
  }

  /**
   * Declares that the sectors previous content is gone, so this job can no longer be abandoned without
   * consequence. Call it as soon as the destructive phase has run.
   */
  protected void markDataDestroyed() {
    dataDestroyed = true;
  }

  /**
   * Points sector.sync_attempt at the attempt that just failed, but only for a job that had already
   * deleted the sectors previous content.
   *
   * Nothing rolls a sync back: deleteOld() runs on an autocommit session and TreeBaseHandler commits
   * every 1000 usages and once more from close(), on the exception path included. A sync that dies
   * mid copy therefore leaves the project holding a partial subtree. Leaving sync_attempt on the last
   * successful attempt makes DatasetSourceDao replay counts the project no longer holds - which is how
   * a half synced ITIS sector reached three COL26.9 release candidates unnoticed in Sep 2026.
   *
   * Pinning the failed attempt instead reports nothing rather than something false: its sector_import
   * row carries no counts, because doMetrics() was never reached.
   */
  private void pinFailedAttempt() {
    if (!dataDestroyed || !updateSectorAttemptOnSuccess) return;
    try (SqlSession session = factory.openSession(true)) {
      session.getMapper(SectorMapper.class).updateLastSync(sectorKey, state.getAttempt());
      LOG.warn("Pinned sector {} to the failed sync attempt {}, its previous content was already deleted", sectorKey, state.getAttempt());
    } catch (RuntimeException e) {
      LOG.error("Failed to pin sector {} to the failed sync attempt {}", sectorKey, state.getAttempt(), e);
    }
  }

  private void updateState(ImportState state) throws InterruptedException {
    setStep(state);
    checkIfCancelled();
  }

  /**
   * A sync cancelled while it was still queued never reaches execute(), so the finally block that closes the
   * sector_import attempt created in this job's constructor never runs and the row is left running forever.
   * ImportJob has had the same hook for the same reason.
   */
  @Override
  protected void onCancelBeforeStart() {
    state.setFinished(LocalDateTime.now());
    state.setError("Canceled before it started");
    try (SqlSession session = factory.openSession(true)) {
      session.getMapper(SectorImportMapper.class).update(state);
    } catch (RuntimeException e) {
      LOG.error("Failed to close the sector import attempt {} of the cancelled {}", state.getAttempt(), this, e);
    }
  }

  @Override
  protected void onFinish() throws Exception {
    if (counter != null) {
      if (isFinished()) {
        counter.completed(sectorKey.getDatasetKey(), state.getDuration() == null ? 0 : state.getDuration() / 1000);
      } else {
        counter.failed(sectorKey.getDatasetKey());
      }
    }
  }

  /**
   * The default runnable does not load attached sectors
   * @throws Exception
   */
  void init() throws Exception {
    init(false);
  }

  void init(boolean loadChildSectors) throws Exception {
    if (requiresCompliantSettings()) {
      try (SqlSession session = factory.openSession(true)) {
        assertCompliantSettings(session);
      }
    }
    // load latest version of the sector again to get the latest target ids
    sector = loadSectorAndUpdateDatasetImport(validateSector);
    loadDecisions();
    if (loadChildSectors) {
      loadAttachedSectors();
    }
    checkIfCancelled();
  }

  /**
   * @return true if the stored settings of the sector and its matching profiles must fit the current code,
   * see SettingsCompliance. The readers skip unknown keys, so a renamed setting would otherwise be ignored silently.
   * The settings are checked when the job starts, so a refused sync fails like any other, before it changed anything:
   * it is recorded in the sector's sync history, and an XRelease fails that one sector.
   * Deletions do not care about settings.
   */
  protected boolean requiresCompliantSettings() {
    return false;
  }

  /**
   * Checks the settings as stored, before any reader sees them: a reader skips an unknown key and fails on a value it
   * cannot read with an error that does not say which setting it is about.
   */
  private void assertCompliantSettings(SqlSession session) {
    var sm = session.getMapper(SettingsMapper.class);
    List<String> problems = new ArrayList<>();
    for (var p : SettingsCompliance.sectorSettings(sm.sectorSettings(sectorKey))) {
      problems.add("sector: " + p);
    }
    for (var row : sm.matchingProfileSettings(sectorKey)) {
      for (var p : SettingsCompliance.sectorSettings(row.getJson())) {
        problems.add("profile " + row.getId() + ": " + p);
      }
    }
    if (!problems.isEmpty()) {
      throw new IllegalArgumentException("Sector " + sectorKey.getDatasetKey() + ":" + sectorKey.getId()
        + " cannot be synced, its stored settings do not fit the current code: "
        + String.join("; ", problems));
    }
  }

  protected Sector loadSectorAndUpdateDatasetImport(boolean validate) {
    try (SqlSession session = factory.openSession(true)) {
      SectorMapper sm = session.getMapper(SectorMapper.class);
      Sector s = sm.get(sectorKey);
      if (s == null) {
        throw new NotFoundException("Sector "+sectorKey+" does not exist");
      }
      var dsInfo = DatasetInfoCache.CACHE.info(sectorKey.getDatasetKey());
      if (dsInfo.origin != DatasetOrigin.PROJECT) {
        throw new IllegalArgumentException("Cannot run a " + getClass().getSimpleName() + " against a " + dsInfo.origin + " dataset");
      }
      // the settings a sync uses: built-in defaults, the matching profiles of the project, then the sector itself
      var profiles = session.getMapper(SectorProfileMapper.class).listMatching(sectorKey);
      settings = SectorSettingsResolver.resolve(s, profiles);
      s.setSettings(SectorSettings.of(settings.getSettings()));
      LOG.info("Sector {} uses {} matching profiles. Setting sources: {}", sectorKey, profiles.size(), settings.getSources());

      if (validate) {
        // assert that target & subject actually exist
        TaxonMapper tm = session.getMapper(TaxonMapper.class);

        SectorDao.verifyTaxon(s, "subject", s::getSubjectAsDSID, tm);
        SectorDao.verifyTaxon(s, "target", s::getTargetAsDSID, tm);
      }
      // load current dataset import
      var currentImp = session.getMapper(DatasetImportMapper.class).current(subjectDatasetKey);
      if (currentImp != null) {
        state.setDatasetAttempt(currentImp.getAttempt());
      }

      return s;
    }
  }

  private void loadDecisions() {
    try (SqlSession session = factory.openSession(true)) {
      PgUtils.consume(() -> session.getMapper(DecisionMapper.class).processSearch(DecisionSearchRequest.byDataset(sectorKey.getDatasetKey(), subjectDatasetKey)),
        ed -> decisions.put(ed.getSubject().getId(), ed)
      );
    }
    LOG.info("Loaded {} editorial decisions for sector {}", decisions.size(), sectorKey);
  }

  private void loadAttachedSectors() {
    try (SqlSession session = factory.openSession(true)) {
      SectorMapper sm = session.getMapper(SectorMapper.class);
      childSectors=sm.listChildSectors(sectorKey);
    }
    long mergeCnt = childSectors.stream().filter(s -> s.getMode() == Sector.Mode.MERGE).count();
    LOG.info("Loaded {} sectors incl {} merge sectors targeting taxa from sector {}", childSectors.size(), mergeCnt, sectorKey);
  }

  abstract void doWork() throws Exception;

  abstract void doMetrics() throws Exception;

  abstract void updateSearchIndex() throws Exception;

  /**
   * @return the live sync metrics of this job. The metrics record is created upfront and does not track
   * the generic job lifecycle itself, so status and step are mirrored from the job on every read -
   * without it the running syncs reported by the SyncState would never show any progress.
   */
  public SectorImport getState() {
    state.setStatus(getStatus());
    state.setStep(getStep());
    return state;
  }

  public DSID<Integer> getSectorKey() {
    return sectorKey;
  }

  @Override
  public String toString() {
    return this.getClass().getSimpleName() + "{" +
        "sectorKey=" + sectorKey +
        ", subjectDatasetKey=" + subjectDatasetKey +
        ", sector=" + sector +
        ", created=" + getCreated() +
        " by " + user +
        '}';
  }
}
