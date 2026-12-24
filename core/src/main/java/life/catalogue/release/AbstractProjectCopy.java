package life.catalogue.release;

import life.catalogue.api.model.*;
import life.catalogue.api.vocab.DatasetOrigin;
import life.catalogue.api.vocab.ImportState;
import life.catalogue.common.lang.Exceptions;
import life.catalogue.common.util.LoggingUtils;
import life.catalogue.concurrent.BackgroundJob;
import life.catalogue.concurrent.DatasetBlockingJob;
import life.catalogue.concurrent.JobExecutor;
import life.catalogue.api.vocab.JobPriority;
import life.catalogue.dao.*;
import life.catalogue.db.CopyDataset;
import life.catalogue.db.mapper.*;
import life.catalogue.es.indexing.NameUsageIndexService;

import java.time.LocalDateTime;
import java.util.function.Supplier;

import javax.annotation.Nullable;

import org.apache.commons.lang3.time.DurationFormatUtils;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.validation.Validator;

import static life.catalogue.common.lang.Exceptions.interruptIfCancelled;

/**
 * Abstract job that copies a project with all its data into a new dataset
 * and allows for custom pre/post work to be done.
 */
public abstract class AbstractProjectCopy extends DatasetBlockingJob {
  protected static final Logger LOG = LoggerFactory.getLogger(AbstractProjectCopy.class);
  protected final SqlSessionFactory factory;
  protected final DatasetImportDao diDao;
  protected final DatasetDao dDao;
  protected final DatasetSourceDao srcDao;
  protected final NameUsageIndexService indexService;
  protected final Validator validator;
  protected final int user;
  protected final int projectKey;
  protected int idMapDatasetKey;
  protected final String actionName;
  protected int attempt;
  protected DatasetImport metrics;
  protected Dataset newDataset;
  protected int newDatasetKey;
  protected boolean mapIds;
  protected DatasetSettings settings;
  protected Dataset base;
  protected final boolean deleteOnError;
  private JobExecutor jobExecutor;
  private Supplier<BackgroundJob> retentionJobFactory;

  private static int projectKey(int baseReleaseOrProjectKey) {
    return DatasetInfoCache.CACHE.info(baseReleaseOrProjectKey).keyOrProjectKey();
  }

  public AbstractProjectCopy(String actionName, SqlSessionFactory factory, DatasetImportDao diDao, DatasetDao dDao, NameUsageIndexService indexService, Validator validator,
                             int userKey, int baseReleaseOrProjectKey, boolean mapIds, boolean deleteOnError) {
    super(projectKey(baseReleaseOrProjectKey), userKey, JobPriority.HIGH);
    var info = DatasetInfoCache.CACHE.info(baseReleaseOrProjectKey);
    this.projectKey = info.keyOrProjectKey();
    DaoUtils.requireProject(projectKey, "Only projects can be duplicated.");
    this.idMapDatasetKey = projectKey; // defaults to project key as the idmap namespace
    this.logToFile = true;
    this.deleteOnError = deleteOnError;
    this.actionName = actionName;
    this.factory = factory;
    this.diDao = diDao;
    this.dDao = dDao;
    this.srcDao = new DatasetSourceDao(factory);
    this.indexService = indexService;
    this.validator = validator;
    this.user = userKey;
    this.mapIds = mapIds;
    // load settings & configs early
    try (SqlSession session = factory.openSession(true)) {
      settings = session.getMapper(DatasetMapper.class).getSettings(projectKey);
    }
    loadConfigs(); // can throw before we create an import record and new dataset if external configs are invalid
    // load data needed for templates & license checks
    dataset = loadDataset(factory, projectKey);
    if (info.origin.isRelease()) {
      base = loadDataset(factory, baseReleaseOrProjectKey);
    }
  }

  public int getDatasetKey() {
    return projectKey;
  }

  public int getNewDatasetKey() {
    return newDatasetKey;
  }

  /**
   * The job record only carries the project as its dataset key, so without these the release or
   * duplicate a job produced cannot be identified from the job history at all.
   * newDatasetKey is only known once initJob has run, which is why the job table updates params
   * rather than only inserting them. The attempt is not in here - it is a column of the job.
   *
   * @param projectKey the project that is being copied
   * @param baseReleaseKey the release an extended release builds on, null for a plain release or duplication
   * @param newDatasetKey the dataset being created, null until the job has started
   */
  public record CopyParams(int projectKey, Integer baseReleaseKey, Integer newDatasetKey) {
  }

  @Override
  public Object getParams() {
    return new CopyParams(projectKey,
      base == null ? null : base.getKey(),
      newDatasetKey == 0 ? null : newDatasetKey);
  }

  /**
   * A release writes its import metrics against the project, which is also the job's dataset key,
   * so the attempt addresses a dataset_import row of exactly that dataset. Only known once initJob ran.
   */
  @Override
  public Integer attempt() {
    return attempt == 0 ? null : attempt;
  }

  public DatasetImport getMetrics() {
    return metrics;
  }

  /**
   * Optional executor to submit the retentionJobFactory job to once the copy has finished successfully.
   * Null in tests and for copies that are not releases.
   */
  public void setJobExecutor(@Nullable JobExecutor jobExecutor) {
    this.jobExecutor = jobExecutor;
  }

  /**
   * Optional factory for a follow up job pruning sector sync history this release no longer pins.
   * Null in tests and for copies that are not releases.
   */
  public void setRetentionJobFactory(@Nullable Supplier<BackgroundJob> retentionJobFactory) {
    this.retentionJobFactory = retentionJobFactory;
  }

  protected void loadConfigs() throws IllegalArgumentException{
    // override to load configs before the new dataset with metadata is created
  }

  protected void modifyDataset(Dataset d) {
    d.setAlias(null); // must be unique
    d.setGbifKey(null); // must be unique
    d.setGbifPublisherKey(null);
    // use the current attempt which gets written into the dataset table only at the end of the (successful) job
    d.setAttempt(attempt);
    d.setNotes(String.format("Created by %s#%s %s.", getJobName(), attempt, getKey()));
  }

  /**
   * Called as the very first thing to finish the initialisation of the job.
   * This includes creating a new import metric and the new dataset
   * @throws Exception
   */
  void initJob() throws Exception {
    // new import/release attempt
    metrics = diDao.createWaiting(projectKey, this, user);
    metrics.setJob(getClass().getSimpleName());
    attempt = metrics.getAttempt();
    LoggingUtils.setDatasetMDC(projectKey, attempt, getClass());
    updateState(ImportState.PREPARING);

    // create new dataset, e.g. release
    newDataset = dDao.copy(projectKey, user, this::modifyDataset);
    newDatasetKey = newDataset.getKey();
    persist(); // the params are only complete now - make the new dataset key findable straight away
  }

  void prepWork() throws Exception {
    // is an id mapping table needed?
    createIdMapTables();
  }

  void finalWork() throws Exception {
    // dont do nothing - override if needed
  }

  @Override
  public void runWithLock() throws Exception {
    checkIfCancelled();
    initJob();

    checkIfCancelled();
    LOG.info("{} project {} to new dataset {}", actionName, projectKey, newDatasetKey);
    // prepare new tables
    updateState(ImportState.PROCESSING);

    // are sequences in place?
    try (SqlSession session = factory.openSession(true)) {
      session.getMapper(DatasetPartitionMapper.class).createSequences(newDatasetKey);;
    }

    // call prep
    checkIfCancelled();
    prepWork();

    // copy data
    checkIfCancelled();
    copyData();

    // subclass specifics
    checkIfCancelled();
    finalWork();

    // remove sequences if not a project
    if (newDataset.getOrigin() != DatasetOrigin.PROJECT) {
      LOG.info("Removing db sequences for {} {}", newDataset.getOrigin(), newDatasetKey);
      try (SqlSession session = factory.openSession(true)) {
        session.getMapper(DatasetPartitionMapper.class).deleteSequences(newDatasetKey);
      }
    }

    checkIfCancelled();
    metrics();
    checkIfCancelled();

    checkIfCancelled();
    postMetrics();
    checkIfCancelled();

    try {
      // ES index
      LOG.info("Index dataset {} into ES", newDatasetKey);
      updateState(ImportState.INDEXING);
      index();
    } catch (Exception e) {
      // allow indexing to fail - sth we can do afterwards again
      LOG.error("Error indexing new dataset {} into ES. Source dataset={}", newDatasetKey, projectKey, e);
    }

    LOG.info("Successfully finished {} project {} into dataset {}", actionName, projectKey, newDatasetKey);

    // prune sector sync history the new release no longer pins.
    // submitted rather than run inline so a failed or slow prune can never fail or stretch the release
    if (retentionJobFactory != null && jobExecutor != null) {
      try {
        jobExecutor.submit(retentionJobFactory.get());
      } catch (IllegalArgumentException e) {
        if (e.getMessage() != null && e.getMessage().contains("is queued already")) {
          // a retention job for this project is already queued from a prior release - nothing to do
          LOG.info("Sector import retention for project {} is already queued: {}", projectKey, e.getMessage());
        } else {
          LOG.error("Failed to submit sector import retention for project {}", projectKey, e);
        }
      } catch (RuntimeException e) {
        LOG.error("Failed to submit sector import retention for project {}", projectKey, e);
      }
    }
  }

  protected void createIdMapTables() throws InterruptedException {
    checkIfCancelled();
    if (mapIds) {
      LOG.info("Create clean id mapping tables with scope {}", idMapDatasetKey);
      try (SqlSession session = factory.openSession(true)) {
        DatasetPartitionMapper dmp = session.getMapper(DatasetPartitionMapper.class);
        DatasetPartitionMapper.IDMAP_TABLES.forEach(t -> {
          dmp.dropTable(t, idMapDatasetKey);
          dmp.createIdMapTable(t, idMapDatasetKey);
        });
      }
    }
  }

  @Override
  protected void onError(Throwable e) {
    LOG.error("Error {} project {} into dataset {}", actionName, projectKey, newDatasetKey, e);
    // cleanup failed remains?
    if (deleteOnError) {
      deleteFailedRemains();
    }
  }

  @Override
  protected void onCancel() {
    LOG.warn("Cancelled {} project {} into dataset {}", actionName, projectKey, newDatasetKey);
    // checkIfCancelled leaves the interrupt flag set, which would interrupt the cleanup itself wherever it has to wait
    Thread.interrupted();
    // cleanup failed remains
    deleteFailedRemains();
  }

  /**
   * Deletes every dataset a failed or cancelled copy has created so far, which can be none at all.
   * It goes by the new dataset and not by newDatasetKey: that is only a pointer to the dataset currently being worked on,
   * which an extended release turns to its temporary project while it merges.
   */
  protected void deleteFailedRemains() {
    if (newDataset != null) {
      deleteFailed(newDataset.getKey());
    }
  }

  /**
   * Never throws, so that a dataset that cannot be deleted neither hides the reason why the copy failed
   * nor keeps the other remains.
   */
  protected final void deleteFailed(int datasetKey) {
    LOG.info("Remove failed {} dataset {} aka {}-{}", actionName, datasetKey, projectKey, attempt);
    try {
      dDao.delete(datasetKey, user);
    } catch (RuntimeException e) {
      LOG.error("Failed to remove the failed {} dataset {}. It has to be deleted manually", actionName, datasetKey, e);
    }
  }

  @Override
  protected void onFinishLocked() throws Exception {
    if (metrics == null) {
      // cancelled or failed before initJob created anything
      return;
    }
    metrics.setFinished(LocalDateTime.now());
    LOG.info("{} took {}", getClass().getSimpleName(), DurationFormatUtils.formatDuration(metrics.getDuration(), "HH:mm:ss"));
    diDao.update(metrics);
    if (mapIds && deleteOnError) {
      LOG.info("Remove id mapping tables for scope {}", idMapDatasetKey);
      try (SqlSession session = factory.openSession(true)) {
        DatasetPartitionMapper dmp = session.getMapper(DatasetPartitionMapper.class);
        DatasetPartitionMapper.IDMAP_TABLES.forEach(t -> dmp.dropTable(t, idMapDatasetKey));
      } catch (Exception e) {
        // avoid any exceptions as it would bring down the finally block
        LOG.error("Failed to remove id mapping tables for scope {}", idMapDatasetKey, e);
      }
    }
  }

  protected void metrics() throws InterruptedException {
    LOG.info("Build import metrics for dataset " + projectKey);
    updateState(ImportState.ANALYZING);
    // update usage counter
    try (SqlSession session = factory.openSession(true)) {
      session.getMapper(DatasetPartitionMapper.class).updateUsageCounter(projectKey);
    }
    // build taxon metrics
    if (newDataset.getOrigin().isRelease()) {
      TaxonMetricsBuilder.rebuildMetrics(factory, newDatasetKey);
    }
    // create new dataset "import" metrics in mother project
    // metrics.maxClassificationDepth needs to be set before!
    diDao.updateMetrics(metrics, newDatasetKey);
    diDao.update(metrics);
  }

  protected void postMetrics() {
    // nothing by default
  }

  protected void copyData() throws InterruptedException {
    LOG.info("Copy data into dataset {}", newDatasetKey);
    updateState(ImportState.INSERTING);
    try (SqlSession session = factory.openSession(false)) {
      copyTable(Sector.class, SectorMapper.class, session);
      copyTable(EditorialDecision.class, DecisionMapper.class, session);
      copyTable(SpeciesEstimate.class, EstimateMapper.class, session);
      copyTable(SectorPublisher.class, SectorPublisherMapper.class, session);
      copyTable(SectorProfile.class, SectorProfileMapper.class, session);
      copyTable(VerbatimSource.class, VerbatimSourceMapper.class, session);
      copyTable(SecondarySource.class, VerbatimSourceSecondaryMapper.class, session);

      copyTable(Reference.class, ReferenceMapper.class, session);

      copyTable(Name.class, NameMapper.class, session);
      copyTable(NameMatch.class, NameMatchMapper.class, session);
      copyTable(NameRelation.class, NameRelationMapper.class, session);
      copyTable(TypeMaterial.class, TypeMaterialMapper.class, session);

      copyTable(NameUsage.class, NameUsageMapper.class, session);

      copyTable(VernacularName.class, VernacularNameMapper.class, session);
      copyTable(Distribution.class, DistributionMapper.class, session);
      copyTable(Treatment.class, TreatmentMapper.class, session);
      copyTable(Media.class, MediaMapper.class, session);
      copyTable(TaxonProperty.class, TaxonPropertyMapper.class, session);
      copyTable(SpeciesInteraction.class, SpeciesInteractionMapper.class, session);
      copyTable(TaxonConceptRelation.class, TaxonConceptRelationMapper.class, session);
      session.commit();
    }
  }

  void updateState(ImportState state) throws InterruptedException {
    checkIfCancelled();
    LOG.info("Change step for dataset {} to {}", newDatasetKey, state);
    setStep(state);
  }

  void updateDataset(Dataset d) {
    try (SqlSession session = factory.openSession(true)) {
      session.getMapper(DatasetMapper.class).update(d);
    }
  }

  protected void index() {
    LOG.info("Build search index for dataset " + newDatasetKey);
    indexService.indexDataset(newDatasetKey);
  }

  <M extends CopyDataset> void copyTable(Class entity, Class<M> mapperClass, SqlSession session) throws InterruptedException {
    checkIfCancelled();
    int count = session.getMapper(mapperClass).copyDataset(projectKey, newDatasetKey, mapIds);
    session.commit();
    LOG.info("Copied {} {}s from {} to {}", count, entity.getSimpleName(), projectKey, newDatasetKey);
  }

  /**
   * The raw attempt, 0 until initJob has run. Its only callers are the release email templates, which
   * must call it explicitly as getAttempt(): freemarker resolves a bare ${job.attempt} to the
   * {@link #attempt()} identity hook, as a method shadows a same named bean property there.
   * They cannot use that hook either - it is null before initJob, which would fail the very
   * release-failed mail that reports a release dying that early.
   */
  public int getAttempt() {
    return attempt;
  }

  public Dataset getNewDataset() {
    return newDataset;
  }
}
