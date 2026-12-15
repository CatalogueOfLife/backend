package life.catalogue.assembly;

import life.catalogue.api.model.*;
import life.catalogue.api.vocab.EntityType;
import life.catalogue.api.vocab.ImportState;
import life.catalogue.api.vocab.Setting;
import life.catalogue.common.lang.InterruptedRuntimeException;
import life.catalogue.dao.EstimateDao;
import life.catalogue.dao.SectorDao;
import life.catalogue.dao.SectorImportDao;
import life.catalogue.dao.SectorSettingsResolver;
import life.catalogue.db.PgUtils;
import life.catalogue.db.SectorProcessable;
import life.catalogue.db.mapper.DatasetMapper;
import life.catalogue.db.mapper.NameMapper;
import life.catalogue.db.mapper.NameUsageMapper;
import life.catalogue.db.mapper.SectorMapper;
import life.catalogue.es.indexing.NameUsageIndexService;
import life.catalogue.event.EventBroker;
import life.catalogue.matching.IdentifierScopeResolver;
import life.catalogue.matching.UsageMatcher;
import life.catalogue.matching.decision.EstimateRematcher;
import life.catalogue.matching.decision.MatchingDao;
import life.catalogue.matching.decision.MatchingResult;
import life.catalogue.matching.decision.RematchRequest;
import life.catalogue.matching.nidx.NameIndex;
import life.catalogue.release.UsageIdGen;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import javax.annotation.Nullable;

import org.apache.commons.lang3.NotImplementedException;
import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;

/**
 * Syncs/imports source data for a given sector into the assembled catalogue
 */
public class SectorSync extends SectorRunnable {
  private static final Logger LOG = LoggerFactory.getLogger(SectorSync.class);

  private final EstimateDao estimateDao;
  private final SectorImportDao sid;
  private final NameIndex nameIndex;
  private final Function<SqlSession, UsageMatcher> matcherSupplier;
  private final boolean projectTarget;
  private boolean disableAutoBlocking;
  private final int targetDatasetKey; // dataset to sync into
  private @Nullable TreeMergeHandlerConfig mergeCfg;
  private List<SimpleName> foreignChildren;
  // map with foreign child id to original parent name
  private final Map<String, Name> foreignChildrenParents = new HashMap<>();
  // entities other sectors or editors attached to the usages of this sector
  private ForeignSectorEntities foreignEntities;
  // ids of the usages of the sector before they are deleted, so their copies keep them
  private @Nullable PreviousUsageIds previousIds;
  private final UsageIdGen usageIdGen;
  private final Supplier<String> nameIdGen;
  private final Supplier<String> typeMaterialIdGen;
  private final @Nullable IdentifierScopeResolver scopeResolver;
  // existing usages a merge sector enriched. They are not part of the sector, so indexSector does not reindex them
  private Set<String> updatedUsageIds = Set.of();
  // true if the project has Setting.UNAVAILABLE_BARE_NAMES on
  private boolean unavailableBareNames;
  private Throwable exception;

  SectorSync(DSID<Integer> sectorKey, int targetDatasetKey, boolean projectTarget, @Nullable TreeMergeHandlerConfig mergeCfg,
             SqlSessionFactory factory, NameIndex nameIndex, Function<SqlSession, UsageMatcher> matcherSupplier, EventBroker bus,
             NameUsageIndexService indexService, SectorDao sdao, SectorImportDao sid, EstimateDao estimateDao,
             @Nullable SyncCounter counter,
             Supplier<String> nameIdGen, Supplier<String> typeMaterialIdGen, UsageIdGen usageIdGen,
             @Nullable IdentifierScopeResolver scopeResolver,
             int user) throws IllegalArgumentException {
    super(sectorKey, true, factory, indexService, sdao, sid, bus, counter, true, user);
    this.projectTarget = projectTarget;
    this.sid = sid;
    this.estimateDao = estimateDao;
    this.nameIndex = nameIndex;
    this.matcherSupplier = matcherSupplier;
    this.targetDatasetKey = targetDatasetKey;
    if (targetDatasetKey != sectorKey.getDatasetKey()) {
      LOG.info("Syncing sector {} into release {}", sectorKey, targetDatasetKey);
    }
    this.nameIdGen = nameIdGen;
    this.usageIdGen = usageIdGen;
    this.typeMaterialIdGen = typeMaterialIdGen;
    this.scopeResolver = scopeResolver;
    this.mergeCfg = mergeCfg;
  }

  @VisibleForTesting
  protected void setMergeCfg(@Nullable TreeMergeHandlerConfig mergeCfg) {
    this.mergeCfg = mergeCfg;
  }

  @Override
  protected boolean requiresCompliantSettings() {
    return true;
  }

  @Override
  protected Sector loadSectorAndUpdateDatasetImport(boolean validate) {
    var s = super.loadSectorAndUpdateDatasetImport(validate);
    // match the target to the target dataset of the sync
    if (validate && s.getTarget() != null && targetDatasetKey != s.getDatasetKey()) {
      try (SqlSession session = factory.openSession()) {
        rematchSectorTarget(s, targetDatasetKey, session);
      }
    }
    return s;
  }

  /**
   * @return true of the target id has changed
   */
  public static boolean rematchSectorTarget(Sector s, int targetDatasetKey, SqlSession session) {
    if (s.getTarget() != null) {
      // try to match by name, never to a usage of the sector itself
      MatchingDao mdao = new MatchingDao(session);
      MatchingResult match = mdao.matchDataset(s.getTarget(), targetDatasetKey, s.getId());
      final String oldID = s.getTarget().getId();
      if (match.isEmpty()) {
        s.getTarget().setId(null);
        LOG.warn("Target of sector {} cannot be matched to target dataset {} - lost {}", s.getKey(), targetDatasetKey, s.getTarget());
      } else if (match.getMatches().size() > 1) {
        s.getTarget().setId(null);
        LOG.warn("Target of sector {} cannot be matched to target dataset {} - multiple names like {}", s.getKey(), targetDatasetKey, s.getTarget());
      } else {
        s.getTarget().setId(match.getMatches().get(0).getId());
        LOG.info("Target of sector {} matched to {} [{}] in target dataset {}", s.getKey(), s.getTarget().getLabel(), s.getTarget().getId(), targetDatasetKey);
      }
      return !Objects.equals(oldID, s.getTargetID());
    }
    return false;
  }

  @Override
  void doWork() throws Exception {
    if (projectTarget) {
      setStep(ImportState.DELETING);
      relinkForeignChildren();
    }
    try {
      if (projectTarget) {
        // only reattach what was detached for good - a failed detach rolls back
        var foreign = new ForeignSectorEntities(factory, sector);
        foreign.detach();
        foreignEntities = foreign;
        previousIds = PreviousUsageIds.read(factory, sector);
        LOG.info("Read the ids of {} usages of sector {} to keep", previousIds.size(), sectorKey);
        deleteOld();
        // from here on the project no longer holds what the last successful attempt measured,
        // so a failure must not leave sector.sync_attempt pointing at it - see pinFailedAttempt()
        markDataDestroyed();
        checkIfCancelled();
      }

      setStep(ImportState.INSERTING);
      processTree();
      checkIfCancelled();

      processBareNames();
      checkIfCancelled();

    } finally {
      if (projectTarget) {
        // run these even if we get errors in the main tree copying
        setStep(ImportState.MATCHING);
        rematchForeignChildren();
        // never mask the error of a failed sync with this one
        try {
          reattachForeignEntities();
        } catch (RuntimeException e) {
          LOG.error("Failed to attach the entities of other sectors to sector {} again", sectorKey, e);
        }
        relinkAttachedSectors();
        rematchEstimates();
      }
    }
  }

  @Override
  void doMetrics() throws Exception {
    // build metrics
    sid.updateMetrics(state, sectorKey.getDatasetKey());
  }

  @Override
  void updateSearchIndex() throws Exception {
    if (projectTarget) {
      indexService.indexSector(sector);
      LOG.info("Reindexed sector {} from search index", sectorKey);
      if (!updatedUsageIds.isEmpty()) {
        indexService.update(targetDatasetKey, updatedUsageIds);
        LOG.info("Reindexed {} existing usages enriched by sector {}", updatedUsageIds.size(), sectorKey);
      }

    } else {
      LOG.debug("Will index merge sector {} at the end of the release. Skip immediate indexing", sectorKey);
    }
  }

  @VisibleForTesting
  void setDisableAutoBlocking(boolean disableAutoBlocking) {
    this.disableAutoBlocking = disableAutoBlocking;
  }

  public Throwable lastException() {
    return exception;
  }

  /**
   * Auto blocking exists to stop two sectors of the same source inserting the same subtree twice.
   * A merge sector that syncs none of the usage entities cannot insert a usage at all - it only enriches
   * usages that already exist, see TreeMergeHandler.acceptThrowsNoCatch - so nothing can be duplicated and
   * blocking it merely prunes its traversal until it silently syncs an empty tree.
   * Only MERGE is exempt: TreeCopyHandler creates every usage it visits regardless of the entity set.
   */
  private static boolean insertsUsages(Sector s) {
    if (s.getMode() != Sector.Mode.MERGE) return true;
    var entities = s.getSettings().getEntities();
    // SectorSettingsResolver defaults entities to all when the sector is loaded, but stay defensive
    return entities == null || entities.isEmpty()
      || entities.contains(EntityType.NAME_USAGE)
      || entities.contains(EntityType.TAXON)
      || entities.contains(EntityType.SYNONYM);
  }

  @Override
  void init() throws Exception {
    super.init(true);
    loadForeignChildren();
    // the setting of the project, also when syncing into the temporary project of an extended release
    try (SqlSession session = factory.openSession()) {
      var projectSettings = session.getMapper(DatasetMapper.class).getSettings(sectorKey.getDatasetKey());
      unavailableBareNames = projectSettings != null && projectSettings.isEnabled(Setting.UNAVAILABLE_BARE_NAMES);
    }
    if (!disableAutoBlocking && insertsUsages(sector)) {
      // also load all sector subjects of the same source to auto block them
      // do not include merge subjects for non merge sectors
      try (SqlSession session = factory.openSession()) {
        AtomicInteger counter = new AtomicInteger();
        PgUtils.consume(
          () -> session.getMapper(SectorMapper.class).processSectors(sectorKey.getDatasetKey(), subjectDatasetKey),
          s -> {
            if (!s.getId().equals(sectorKey.getId()) &&
                s.getSubject() != null &&
                s.getSubject().getId() != null &&
                (s.getMode() != Sector.Mode.MERGE || sector.getMode() == Sector.Mode.MERGE)
            ) {
              EditorialDecision d = new EditorialDecision();
              d.setSubject(s.getSubject());
              d.setDatasetKey(sectorKey.getDatasetKey());
              d.setSubjectDatasetKey(subjectDatasetKey);
              d.setMode(EditorialDecision.Mode.BLOCK);
              d.setNote("Auto blocked subject of sector " + s.getId());
              decisions.put(s.getSubject().getId(), d);
              counter.incrementAndGet();
              LOG.info("Auto block {} [{}] of sector {} while syncing sector {}", s.getSubject().getLabel(), s.getSubject().getId(), s.getId(), sectorKey);
            }
          }
        );
        LOG.info("Loaded {} sector subjects for auto blocking", counter);
      }
    }
    // ignore block decisions that match the subject itself!
    if (sector.getSubject() != null && sector.getSubject().getId() != null
      && decisions.containsKey(sector.getSubject().getId())
      && decisions.get(sector.getSubject().getId()).getMode().equals(EditorialDecision.Mode.BLOCK)
    ) {
      decisions.remove(sector.getSubject().getId());
      LOG.warn("Removed block decision for {} which is the subject of sector {}", sector.getSubject(), sectorKey);
    }
    // load override decisions
    if (mergeCfg != null && mergeCfg.xCfg.decisions.containsKey(subjectDatasetKey)) {
      int counter = 0;
      try (var session = factory.openSession()) {
        MatchingDao mdao = new MatchingDao(session);
        for (var d : mergeCfg.xCfg.decisions.get(subjectDatasetKey)) {
          if (d.getSubject() == null || d.getSubject().getName() == null) {
            LOG.warn("Override decision for source {} in config without subject name", subjectDatasetKey);
            continue;
          }
          var m = mdao.matchDataset(d.getSubject(), subjectDatasetKey);
          if (m.isEmpty()) {
            LOG.warn("Override decision for {} in source {} does not match any source name", d.getSubject(), subjectDatasetKey);
          } else if (m.getMatches().size() > 1){
            LOG.warn("Override decision for {} in source {} does match multiple source names", d.getSubject(), subjectDatasetKey);
          } else {
            var mu = m.getMatches().get(0);
            d.getSubject().setId(mu.getId());
            d.getSubject().setBroken(false);
            decisions.put(d.getSubject().getId(), d);
            counter++;
          }
        }
      }
      LOG.info("Loaded {} XR override decisions for source {}", counter, subjectDatasetKey);
    }
  }

  private void loadForeignChildren() {
    try (SqlSession session = factory.openSession(true)) {
      NameUsageMapper num = session.getMapper(NameUsageMapper.class);
      foreignChildren = num.foreignChildren(sectorKey);
    }
    LOG.info("Loaded {} children from other sectors with a parent from sector {}", foreignChildren.size(), sectorKey);
  }

  /**
   * Rematch all broken estimates that fall into this sector
   */
  private void rematchEstimates() {
    RematchRequest req = new RematchRequest(sectorKey.getDatasetKey(), true);
    EstimateRematcher.match(estimateDao, req, user);
  }

  /**
   * Temporarily relink all foreign children to the target taxon
   * so we don't break referential integrity when deleting the sector.
   */
  private void relinkForeignChildren() {
    final String newParentID = sector.getTargetID(); // can be null !!!
    processForeignChildren((num, sn) -> {
        // remember original parent
        NameUsage parent = num.get(DSID.of(sectorKey.getDatasetKey(), sn.getParent()));
        foreignChildrenParents.put(sn.getId(), parent.getName());
        // update to new parent
        num.updateParentId(DSID.of(sectorKey.getDatasetKey(), sn.getId()), newParentID, user);
    });
  }
  
  /**
   * Link all foreign children back to their original parent inside the sector. The copy of a source usage keeps the
   * id of its previous copy, so the parent is the usage with the id of the former parent, or its accepted name if the
   * source made it a synonym. Only a parent that is gone - its source usage was removed or has a new id - is looked up
   * by name. If it does not exist anymore the child stays linked to the sectors target taxon.
   */
  private void rematchForeignChildren() {
    try (SqlSession session = factory.openSession(false)) {
      final MatchingDao mdao = new MatchingDao(session);
      final NameUsageMapper read = session.getMapper(NameUsageMapper.class);

      processForeignChildren((num, sn) -> {
        String parentId = acceptedOf(read, sn.getParent());
        if (parentId == null) {
          Name parent = foreignChildrenParents.get(sn.getId());
          List<Taxon> matches = mdao.matchSector(parent, sector);
          if (matches.isEmpty()) {
            LOG.warn("{} with parent {} in sector {} cannot be rematched", sn.getName(), parent, sector.getKey());
          } else {
            if (matches.size() > 1) {
              LOG.warn("{} with parent {} in sector {} matches {} times - pick first {}", sn.getName(), parent, sector.getKey(), matches.size(), matches.get(0));
            }
            parentId = matches.get(0).getId();
          }
        }
        if (parentId != null) {
          num.updateParentId(DSID.of(sectorKey.getDatasetKey(), sn.getId()), parentId, user);
        }
      });
    }
  }

  /**
   * @return the id of the accepted usage that has the given id in the project, or of the accepted name of the synonym
   *         that has it. Null if there is neither.
   */
  private @Nullable String acceptedOf(NameUsageMapper num, @Nullable String id) {
    if (id == null) return null;
    SimpleName u = num.getSimple(DSID.of(sectorKey.getDatasetKey(), id));
    if (u != null && u.getStatus() != null && u.getStatus().isSynonym()) {
      u = u.getParent() == null ? null : num.getSimple(DSID.of(sectorKey.getDatasetKey(), u.getParent()));
    }
    return u == null || u.getStatus() == null || !u.getStatus().isTaxon() ? null : u.getId();
  }
  
  private void reattachForeignEntities() {
    if (foreignEntities == null) return;
    foreignEntities.reattach();
    if (foreignEntities.getDropped() > 0) {
      LOG.warn("Dropped {} entities of other sectors whose usage is no longer synced by sector {}", foreignEntities.getDropped(), sectorKey);
      state.addWarning(String.format("%d entities of other sectors were dropped, as their usage is no longer synced", foreignEntities.getDropped()));
    }
  }

  private void processForeignChildren(BiConsumer<NameUsageMapper, SimpleName> processor) {
    int counter = 0;
    try (SqlSession session = factory.openSession(ExecutorType.BATCH, false)) {
      NameUsageMapper num = session.getMapper(NameUsageMapper.class);
      for (SimpleName u : foreignChildren) {
        processor.accept(num, u);
        if (counter++ % 10000 == 0) {
          session.commit();
        }
      }
      session.commit();
    }
  }
  
  private void relinkAttachedSectors() {
    try (SqlSession session = factory.openSession(false)) {
      SectorMapper sm = session.getMapper(SectorMapper.class);
      MatchingDao mdao = new MatchingDao(session);
      NameUsageMapper num = session.getMapper(NameUsageMapper.class);
      for (Sector s : childSectors) {
        // the copy of the same source usage has the id of the target again
        if (s.getTargetID() != null && s.getTargetID().equals(acceptedOf(num, s.getTargetID()))) {
          continue;
        }
        List<Taxon> matches = mdao.matchSector(s.getTarget(), sector);
        if (matches.size()==1) {
          s.getTarget().setId(matches.get(0).getId());
          
        } else {
          String warning;
          s.getTarget().setId(null);
          if (matches.isEmpty()) {
            warning = "Child sector " + s.getKey() + " cannot be rematched to synced sector " + sector.getKey() + " - lost " + s.getTarget();
          } else {
            warning = "Child sector " + s.getKey() + " cannot be rematched to synced sector " + sector.getKey() + " - multiple names like  " + s.getTarget();
          }
          LOG.warn(warning);
          state.addWarning(warning);
        }
        sm.update(s);
      }
      session.commit();
    }
  }

  private TreeBaseHandler sectorHandler(){
    final TreeBaseHandler handler;
    if (sector.getMode() == Sector.Mode.MERGE) {
      var merger = new TreeMergeHandler(targetDatasetKey, subjectDatasetKey, decisions, factory, matcherSupplier, nameIndex, user, sector, state, mergeCfg, nameIdGen, typeMaterialIdGen, usageIdGen, scopeResolver);
      if (projectTarget) {
        // releases index everything at the end, only a project needs to reindex the usages a merge enriched
        merger.trackUpdatedUsages();
      }
      if (settings != null && SectorSettingsResolver.SECTOR.equals(settings.getSources().get("nameTypes"))) {
        merger.nameTypesBySector();
      }
      handler = merger;
    } else {
      handler = new TreeCopyHandler(targetDatasetKey, decisions, factory, nameIndex, user, sector, state);
    }
    if (previousIds != null) {
      handler.reuseIds(previousIds);
    }
    if (unavailableBareNames) {
      handler.useUnavailableBareNames();
    }
    return handler;
  }

  /**
   * Make sure to apply all changes to targetDatasetKey not the sectors datasetKey!
   */
  private void processTree() throws InterruptedException {
    final Set<String> blockedIds = decisions.values().stream()
        .filter(ed -> ed.getMode().equals(EditorialDecision.Mode.BLOCK) && ed.getSubject().getId() != null)
        .map(ed -> ed.getSubject().getId())
        .collect(Collectors.toSet());

    try (SqlSession session = factory.openSession(false);
         TreeHandler treeHandler = sectorHandler()
    ){
      NameUsageMapper um = session.getMapper(NameUsageMapper.class);
      LOG.info("{} taxon tree {} to {}. Blocking {} nodes", sector.getMode(),
        sector.getSubject() == null ? "without subject" : sector.getSubject(),
        sector.getTarget() == null ? "entire target dataset" : sector.getTarget(),
        blockedIds.size()
      );

      if (sector.getMode() == Sector.Mode.ATTACH || sector.getMode() == Sector.Mode.MERGE) {
        String rootID = sector.getSubject() == null ? null : sector.getSubject().getId();
        TreeTraversalParameter ttp = TreeTraversalParameter.dataset(subjectDatasetKey, rootID, blockedIds);
        // count what the traversal actually yields. A sync that reaches no usage at all looks exactly like
        // an empty source in the metrics, so say out loud when blocked subtrees are the reason.
        final AtomicInteger visited = new AtomicInteger();
        PgUtils.consume(
          () -> um.processTree(ttp, sector.getMode() == Sector.Mode.MERGE, false),
          u -> {
            visited.incrementAndGet();
            treeHandler.accept(u);
          }
        );
        if (visited.get() == 0 && !blockedIds.isEmpty()) {
          LOG.warn("Sector {} traversed no usage of source {} at all. Its entire tree is excluded by {} blocked subtrees: {}",
            sectorKey, subjectDatasetKey, blockedIds.size(), String.join(", ", blockedIds));
        }

      } else if (sector.getMode() == Sector.Mode.UNION) {
        LOG.info("Traverse taxon tree at {}, ignoring immediate children above rank {}. Blocking {} nodes", sector.getSubject().getId(), sector.getPlaceholderRank(), blockedIds.size());
        // in UNION mode do not attach the subject itself, just its children
        // if we have a placeholder rank configured ignore children of that rank or higher
        // see https://github.com/CatalogueOfLife/clearinghouse-ui/issues/518
        for (NameUsageBase child : um.children(DSID.of(subjectDatasetKey, sector.getSubject().getId()), sector.getPlaceholderRank())){
          if (blockedIds.contains(child.getId())) {
            LOG.info("Skip blocked child {}", child);
            continue;
          }
          if (child.isSynonym()) {
            LOG.info("Add synonym child {}", child);
            treeHandler.accept(child);
          } else {
            LOG.info("Traverse child {}", child);
            TreeTraversalParameter ttp = TreeTraversalParameter.dataset(subjectDatasetKey, child.getId(), blockedIds);
            PgUtils.consume(
              () -> um.processTree(ttp, false, false),
              treeHandler
            );
          }
          treeHandler.reset();
        }

      } else {
        throw new NotImplementedException(sector.getMode() + " sectors are not supported");
      }
      if (treeHandler.hasThrown()) {
        LOG.error("TreeHandler has thrown an exception. Abort sector {}", sectorKey);
        exception = treeHandler.lastException();
        throw new SyncException("Sync of sector "+ sectorKey +" has thrown an exception", exception);
      }
      LOG.info("Synced {} taxa and {} synonyms from sector {}", state.getTaxonCount(), state.getSynonymCount(), sectorKey);
      LOG.info("Sync name & taxon relations from sector {}", sectorKey);
      treeHandler.copyRelations();

      // copy handler stats to metrics
      state.setAppliedDecisionCount(treeHandler.getDecisionCounter());
      state.setIgnoredByReasonCount(Map.copyOf(treeHandler.getIgnoredCounter()));
      if (treeHandler instanceof TreeMergeHandler mh) {
        updatedUsageIds = mh.getUpdatedUsageIds();
      }

    } catch (InterruptedRuntimeException e) {
      // tree handlers are throwing consumer which wrap exceptions as runtime exceptions - unpack them!
      throw e.asChecked();
    }
  }

  public Throwable getException() {
    return exception;
  }

  /**
   * A merge enriches existing names with the bare names of its source.
   * If the project wants them, every sync also copies the bare names its source knows to be unavailable,
   * see Setting.UNAVAILABLE_BARE_NAMES. A merge does both in one pass.
   */
  private void processBareNames() throws InterruptedException {
    if (sector.getMode() != Sector.Mode.MERGE) {
      if (unavailableBareNames) {
        try (TreeBaseHandler treeHandler = sectorHandler()) {
          treeHandler.copyBareNames(factory);
        } catch (InterruptedRuntimeException e) {
          throw e.asChecked();
        }
      }
    } else {
      try (SqlSession session = factory.openSession(false);
           TreeMergeHandler treeHandler = (TreeMergeHandler) sectorHandler()
      ){
        LOG.info("Merge bare names");
        var num = session.getMapper(NameUsageMapper.class);
        try (var cursor = num.processDatasetBareNames(subjectDatasetKey, null, null)){
          for (var bn : cursor) {
            treeHandler.acceptName(bn.getName());
          }
        } catch (IOException e) {
          throw new RuntimeException(e);
        }

        if (treeHandler.hasThrown()) {
          exception = treeHandler.lastException();
          LOG.error("Sync has thrown an exception. Abort sector {}", sectorKey, exception);
          throw new SyncException("Sync of sector "+ sectorKey +" has thrown an exception", exception);
        }
        LOG.info("Updated {} names from sector {}", treeHandler.getUpdated(), sectorKey);

      } catch (InterruptedRuntimeException e) {
        // tree handlers are throwing consumer which wrap exceptions as runtime exceptions - unpack them!
        throw e.asChecked();
      }
    }
  }

  private void deleteOld() {
    if (!sector.getDatasetKey().equals(targetDatasetKey)) {
      throw new IllegalArgumentException(String.format("Deleting sector data can only be done in the project %s, not in dataset %s", sector.getDatasetKey(), targetDatasetKey));
    }
    try (SqlSession session = factory.openSession(true)) {
      // a merge sector gives names of other sectors its references, which the sync will do again
      int foreign = session.getMapper(NameMapper.class).removeForeignPublishedIn(sector);
      if (foreign > 0) {
        LOG.info("Removed {} publishedIn references from names outside of sector {}", foreign, sector);
      }
      // TODO: deal with species estimates separately as they are on a shared table
      for (Class<? extends SectorProcessable<?>> m : SectorProcessable.MAPPERS) {
        int count = session.getMapper(m).deleteBySector(sector);
        LOG.info("Deleted {} existing {}s from sector {}", count, m.getSimpleName().replaceAll("Mapper", ""), sector);
      }
    }
  }

  /**
   * A sync still queued when the server stops stays WAITING, so the next start resubmits it through
   * SyncManager.rescheduleInterrupted. Cancelling it here, as the executor does with other queued jobs, meant
   * that a blue-green deploy silently dropped every queued sync.
   */
  @Override
  public boolean resubmitAfterStop() {
    return true;
  }
}
