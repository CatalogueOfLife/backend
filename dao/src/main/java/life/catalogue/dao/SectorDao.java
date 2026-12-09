package life.catalogue.dao;

import life.catalogue.api.model.*;
import life.catalogue.api.search.NameUsageWrapper;
import life.catalogue.api.search.SectorSearchRequest;
import life.catalogue.api.vocab.DatasetOrigin;
import life.catalogue.api.vocab.License;
import life.catalogue.db.SectorProcessable;
import life.catalogue.db.mapper.*;
import life.catalogue.es.indexing.NameUsageIndexService;

import org.gbif.nameparser.api.Rank;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import javax.annotation.Nullable;

import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validator;

public class SectorDao extends DatasetEntityDao<Integer, Sector, SectorMapper> {
  public final static Set<Rank> PUBLISHER_SECTOR_RANKS = Set.of(Rank.GENUS, Rank.SPECIES, Rank.SUBSPECIES, Rank.VARIETY, Rank.FORM);
  @SuppressWarnings("unused")
  private static final Logger LOG = LoggerFactory.getLogger(SectorDao.class);
  private final NameUsageIndexService indexService;
  private final TaxonDao tDao;

  public SectorDao(SqlSessionFactory factory, NameUsageIndexService indexService, TaxonDao tDao, Validator validator) {
    super(true, factory, Sector.class, SectorMapper.class, validator);
    this.indexService = indexService;
    this.tDao = tDao;
  }
  
  public ResultPage<Sector> search(SectorSearchRequest request, Page page) {
    validate(request);
    Page p = page == null ? new Page() : page;
    try (SqlSession session = factory.openSession()) {
      SectorMapper sm = session.getMapper(SectorMapper.class);
      List<Sector> result = sm.search(request, p);
      if (request.isNested()) {
        // find nested sectors by searching for the usage and then look for all sectors underneath!
        var num = session.getMapper(NameUsageMapper.class);
        List<SimpleName> usages = new ArrayList<>(); // we want a mutable list
        if (request.getId() != null) {
          var sn = num.getSimple(DSID.of(request.getDatasetKey(), request.getId()));
          if (sn != null) {
            usages.add(sn);
          }

        } else if (request.getName() != null) {
          usages.addAll(num.findSimple(request.getDatasetKey(), null, null, request.getRank(), request.getName()));

        } else {
          throw new IllegalArgumentException("A nested sector search requires either an ID or NAME parameter");
        }
        // we don't want synonyms for sector attachment points
        usages.removeIf(SimpleName::isSynonym);
        LOG.info("Found {} taxa matching name={}, rank={} and id={} for the nested sector query", usages.size(), request.getName(), request.getRank(), request.getId());
        if (!usages.isEmpty()) {
          Set<Integer> nestedSectorsKeys = new HashSet<>();
          final var key = DSID.<String>root(request.getDatasetKey());
          for (var u : usages) {
            // the sectors targeting the usage itself are regular hits already
            nestedSectorsKeys.addAll( sm.listDescendantSectorKeys(key.id(u.getId()), false) );
          }
          if (!nestedSectorsKeys.isEmpty()) {
            // nested sectors do exist!
            // make them pageable after the regular hits
            final int regularCnt = sm.countSearch(request);
            final int nestedCnt = nestedSectorsKeys.size();
            LOG.info("Found {} nested sectors in addition to {} regular sectors for {} {}", nestedCnt, regularCnt, request.getRank(), request.getName());
            if (regularCnt < p.getLimitWithOffset()) {
              // we need to add nested results, which are paged after all regular hits
              final int nestedOffset = Math.max(0, p.getOffset() - regularCnt);
              List<Integer> nestedKeys = nestedSectorsKeys.stream()
                .sorted()
                .collect(Collectors.toList());
              // we might need to apply request filters to the sectors, so we cannot just load the requested page:
              // skip the first nestedOffset sectors passing the filters, then fill up the page
              int skipped = 0;
              for (var sKey : nestedKeys) {
                if (result.size() >= p.getLimit()) {
                  break;
                }
                var s = sm.get(DSID.of(request.getDatasetKey(), sKey));
                if (s != null && filterSector(s, request)) {
                  if (skipped < nestedOffset) {
                    skipped++;
                  } else {
                    result.add(s);
                  }
                }
              }
            }
            return new ResultPage<>(p, regularCnt+nestedCnt, result);
          }
        }
      }
      return new ResultPage<>(p, result, () -> sm.countSearch(request));
    }
  }

  private static boolean isBroken(SimpleNameLink sn) {
    return sn != null && sn.isBroken();
  }

  private static boolean isStale(SimpleNameLink sn) {
    return sn != null && sn.isStale();
  }

  private boolean filterSector(Sector s, SectorSearchRequest req) {
    if (req.isBroken() && !isBroken(s.getTarget()) && !isBroken(s.getSubject())) {
      return false;
    }
    if (req.isStale() && !isStale(s.getTarget()) && !isStale(s.getSubject())) {
      return false;
    }
    if (req.getMode() != null && !req.getMode().isEmpty() && !req.getMode().contains(s.getMode())) {
      return false;
    }
    if (req.getRank() != null && s.getSubject() != null && !Objects.equals(s.getSubject().getRank(), req.getRank())) {
      return false;
    }
    if (req.getModifiedBy() != null
      && !Objects.equals(s.getCreatedBy(), req.getModifiedBy())
      && !Objects.equals(s.getModifiedBy(), req.getModifiedBy())
    ) {
      return false;
    }
    if (req.isWithoutData()) {
      // TODO: how???
    }
    return true;
  }

  /**
   * Lists all projects that have at least one decision on the given subject dataset key.
   */
  public List<Integer> listProjects(Integer subjectDatasetKey) {
    try (SqlSession session = factory.openSession()) {
      return session.getMapper(DecisionMapper.class).listProjectKeys(subjectDatasetKey);
    }
  }

  static void validate(SectorSearchRequest req) {
    if (req.isWithoutData() && req.getDatasetKey() == null) {
      throw new IllegalArgumentException("DatasetKey must be given if withoutData filter is requested");
    }
    if (req.isDuplicates() && req.isNested()) {
      throw new IllegalArgumentException("The duplicates filter cannot be combined with nested sectors");
    }
  }

  /**
   * The sectors a release was built from which contributed nothing to it, see SectorMapper.listNotInRelease.
   * @param releaseKey a release or extended release
   * @throws IllegalArgumentException if the dataset is no release
   */
  public List<Sector> listNotInRelease(int releaseKey) {
    DatasetInfoCache.CACHE.info(releaseKey, DatasetOrigin.RELEASE, DatasetOrigin.XRELEASE);
    try (SqlSession session = factory.openSession()) {
      return session.getMapper(SectorMapper.class).listNotInRelease(releaseKey);
    }
  }

  /**
   * The source datasets with sectors a release was built from which contributed nothing at all to it,
   * see SectorMapper.listNonContributingSources.
   * @param releaseKey a release or extended release
   * @throws IllegalArgumentException if the dataset is no release
   */
  public List<NonContributingSource> listNonContributingSources(int releaseKey) {
    DatasetInfoCache.CACHE.info(releaseKey, DatasetOrigin.RELEASE, DatasetOrigin.XRELEASE);
    try (SqlSession session = factory.openSession()) {
      return session.getMapper(SectorMapper.class).listNonContributingSources(releaseKey);
    }
  }

  /**
   * Groups of sectors sharing the same subject, i.e. potential duplicates.
   * All request filters apply to the sectors before they are grouped, the page applies to the groups.
   */
  public ResultPage<SectorDuplicate> duplicates(SectorSearchRequest request, Page page) {
    validate(request);
    Page p = page == null ? new Page() : page;
    try (SqlSession session = factory.openSession()) {
      SectorMapper sm = session.getMapper(SectorMapper.class);
      List<SectorDuplicate> result = new ArrayList<>();
      for (var group : sm.duplicates(request, p)) {
        List<Sector> sectors = new ArrayList<>();
        for (int key : group.getKeys()) {
          sectors.add(sm.get(DSID.of(group.getDatasetKey(), key)));
        }
        result.add(new SectorDuplicate(group.getDatasetKey(), group.getSubjectDatasetKey(), group.getSubjectId(), sectors));
      }
      return new ResultPage<>(p, result, () -> sm.countDuplicates(request));
    }
  }

  @Override
  public DSID<Integer> create(Sector s, int user) {
    validate(s);
    s.applyUser(user);
    try (SqlSession session = factory.openSession(ExecutorType.SIMPLE, false)) {
      SectorMapper mapper = session.getMapper(SectorMapper.class);
      TaxonMapper tm = session.getMapper(TaxonMapper.class);

      // make sure we have a managed dataset - otherwise sectors cannot be created and we lack an id sequence to generate a key!
      DatasetOrigin origin = DatasetInfoCache.CACHE.info(s.getDatasetKey()).origin;
      if (origin == null) {
        throw new IllegalArgumentException("dataset " + s.getDatasetKey() + " does not exist");
      } else if (origin != DatasetOrigin.PROJECT) {
        throw new IllegalArgumentException("dataset " + s.getDatasetKey() + " is not a project but of origin " + origin);
      }
      // a source under an incompatible license would only fail at every sync, so refuse the sector right away
      requireCompatibleLicense(s, session.getMapper(DatasetMapper.class));

      // check if source is a placeholder node
      parsePlaceholderRank(s);

      // reload full source and target
      var subject = reloadTaxon(s, "subject", s::getSubjectAsDSID, s::setSubject, tm);
      var target = reloadTaxon(s, "target", s::getTargetAsDSID, s::setTarget, tm);

      // Sectors may share a subject, including several subject less merge sectors from the same source.
      // They are not blocked but reported as potential duplicates, see https://github.com/CatalogueOfLife/backend/issues/1581
      if (subject == null) {
        if (s.getMode() == Sector.Mode.HIERARCHY) {
          // a project's higher classification can only be delegated to one target — enforce one HIERARCHY sector per project
          var other = mapper.listByDataset(s.getDatasetKey(), null, Sector.Mode.HIERARCHY);
          if (other != null && !other.isEmpty()) {
            throw new IllegalArgumentException("A hierarchy sector in project " + s.getDatasetKey() + " exists already");
          }
        } else if (s.getMode() != Sector.Mode.MERGE) {
          throw new IllegalArgumentException(s.getMode() + " sector in project " + s.getDatasetKey() + " does not have a subject");
        }
      }

      // make sure the priority is not taken, otherwise make room
      updatePriorities(s, mapper);

      // creates sector key
      mapper.create(s);

      // for the UI to quickly render something we create a few direct children in the target !!!
      List<Taxon> toCopy = new ArrayList<>();
      // create direct children in catalogue
      if (Sector.Mode.ATTACH == s.getMode()) {
        // one taxon in ATTACH mode
        toCopy.add(subject);
      } else if (Sector.Mode.UNION == s.getMode()){
        // several taxa in UNION mode
        toCopy = tm.children(s.getSubjectAsDSID(), s.getPlaceholderRank(), new Page(0, 5));
      } else {
        // none in MERGE mode
      }

      if (!toCopy.isEmpty()) {
        for (Taxon t : toCopy) {
          t.setVerbatimSourceKey(createVerbatimSource(s.getDatasetKey(), s.getId(), t, session));
          t.getName().setVerbatimSourceKey(t.getVerbatimSourceKey());
          t.setSectorKey(s.getId());
          TaxonDao.copyTaxon(session, t, s.getTargetAsDSID(), user);
        }
        indexService.add(toCopy.stream()
          .map(t -> {
            NameUsageWrapper w = new NameUsageWrapper(t);
            w.setSectorDatasetKey(s.getSubjectDatasetKey());
            return w;
          })
          .collect(Collectors.toList()))
        ;
      }

      session.commit();
      return s.getKey();
    }
  }

  private static void requireCompatibleLicense(Sector s, DatasetMapper dm) {
    Dataset project = dm.get(s.getDatasetKey());
    Dataset source = s.getSubjectDatasetKey() == null ? null : dm.get(s.getSubjectDatasetKey());
    if (project != null && source != null && !License.isCompatible(source.getLicense(), project.getLicense())) {
      throw new IllegalArgumentException(String.format("License %s of source dataset %s %s is not compatible with license %s of project %s",
        source.getLicense(), source.getKey(), source.getTitle(), project.getLicense(), project.getKey()));
    }
  }

  private int createVerbatimSource(int datasetKey, int sectorKey, DSID<String> src, SqlSession session) {
    var vsm = session.getMapper(VerbatimSourceMapper.class);
    var vs = new VerbatimSource();
    vs.setId(vsm.getMaxID(datasetKey)+1);
    vs.setDatasetKey(datasetKey);
    vs.setSectorKey(sectorKey);
    vs.setSourceId(src.getId());
    vs.setSourceDatasetKey(src.getDatasetKey());
    vsm.create(vs);
    return vs.getId();
  }
  public static Taxon verifyTaxon(Sector s, String kind, Supplier<DSID<String>> getter, TaxonMapper tm) {
    DSID<String> did = getter.get();
    Taxon tax = null;
    if (did != null) {
      tax = tm.get(did);
      if (tax == null) {
        throw new IllegalArgumentException(kind + " ID " + did.getId() + " not existing in dataset " + did.getDatasetKey());
      }
    } else if (s.getMode() != Sector.Mode.MERGE && s.getMode() != Sector.Mode.HIERARCHY){
      // MERGE and HIERARCHY sectors don't have a subject/target taxon
      throw new IllegalArgumentException(kind + " required for " + s.getMode() + " sector");
    }
    return tax;
  }

  private static Taxon reloadTaxon(Sector s, String kind, Supplier<DSID<String>> getter, Consumer<SimpleNameLink> setter, TaxonMapper tm) {
    Taxon tax = verifyTaxon(s, kind, getter, tm);
    if (tax != null) {
      setter.accept(tax.toSimpleNameLink());
    } else {
      setter.accept(null);
    }
    return tax;
  }

  @Override
  protected void validate(Sector s) throws ConstraintViolationException {
    // a client still sending the flat sector shape would store empty settings, as ZooBank's sector 2278 got on 2026-12-04
    if (!s.getFlatSettings().isEmpty()) {
      throw new IllegalArgumentException("Sync settings must be nested in settings, found them at the top level of the sector: "
        + String.join(", ", s.getFlatSettings()) + ". Reload the page or update the client.");
    }
    super.validate(s);
    // reject a broken regex on save: a merge would only log and skip a blocked name pattern
    SectorProfileDao.validatePatterns(s.getSettings());
  }

  @Override
  protected void updateBefore(Sector s, Sector old, int user, SectorMapper mapper, SqlSession session) {
    parsePlaceholderRank(s);
    if (s.getMode() != Sector.Mode.MERGE && s.getMode() != Sector.Mode.HIERARCHY && s.getTarget() == null) {
      throw new IllegalArgumentException(String.format("%s sector %s must have a target", s.getMode(), s.getKey()));
    }
    if (s.getMode() != old.getMode()) {
      throw new IllegalArgumentException(String.format("Sector mode is immutable and cannot be changed from %s to %s", s.getMode(), old.getMode()));
    }
    requireTaxonIdExists(s.getTargetAsDSID(), session);
    // subject and target are a denormalised copy of the linked usages and never taken from the client
    TaxonMapper tm = session.getMapper(TaxonMapper.class);
    s.setSubject(refreshLink(s.getSubject(), old.getSubject(), s::getSubjectAsDSID, tm));
    s.setTarget(refreshLink(s.getTarget(), old.getTarget(), s::getTargetAsDSID, tm));
    if (s.getPriority() != null && !Objects.equals(s.getPriority(), old.getPriority())) {
      updatePriorities(s, mapper);
    }
  }

  /**
   * Keeps the stored link while its id is unchanged, so a stale link stays visible until it gets rematched.
   * A newly linked id copies name and authorship from its usage. An id that does not resolve keeps what was given,
   * so the broken link can still be rematched by name.
   */
  private static SimpleNameLink refreshLink(SimpleNameLink link, SimpleNameLink old, Supplier<DSID<String>> getter, TaxonMapper tm) {
    if (link == null || link.getId() == null) {
      return link;
    }
    if (old != null && link.getId().equals(old.getId())) {
      return old;
    }
    Taxon tax = tm.get(getter.get());
    return tax == null ? link : tax.toSimpleNameLink();
  }
  private static void requireTaxonIdExists(DSID<String> key, SqlSession session){
    if (key != null && key.getId() != null) {
      if (!session.getMapper(NameUsageMapper.class).exists(key)) {
        throw new IllegalArgumentException("ID " + key.getId() + " not existing in dataset " + key.getDatasetKey());
      }
    }
  }

  private static void updatePriorities(Sector s, SectorMapper mapper){
    if (s.getPriority() != null) {
      // does that priority already exist? If so, make room
      var pk = mapper.getByPriority(s.getDatasetKey(), s.getPriority());
      if (pk != null) {
        // to avoid constraint problems we need to shift this and lower prios
        int num = mapper.incLowerPriorities(s.getDatasetKey(), s.getPriority());
        LOG.debug("Shifted {} lower priority sectors for dataset {}", num, s.getDatasetKey());
      }
    }
  }

  public static boolean parsePlaceholderRank(Sector s){
    if (s.getSubject() != null) {
      RankID subjId = RankID.parseID(s.getSubjectDatasetKey(), s.getSubject().getId());
      if (subjId.rank != null) {
        s.setPlaceholderRank(subjId.rank);
        s.getSubject().setId(subjId.getId());
        return true;
      }
    }
    return false;
  }

  /**
   * Move also root target taxa of the sector in case the target was changed.
   * We already verified the target taxon exists in the before update...
   */
  @Override
  protected boolean updateAfter(Sector obj, Sector old, int user, SectorMapper mapper, SqlSession session, boolean keepSessionOpen) {
    // update usages in case the target has changed and it wasn't a MERGE!
    if (obj.getMode() != Sector.Mode.MERGE && simpleNameID(obj.getTarget()) != null && !Objects.equals(simpleNameID(old.getTarget()), simpleNameID(obj.getTarget()))) {
      // loop over sector root taxa as the old target id might be missing or even wrong. Only trust real usage data!
      final DSID<String> key = DSID.of(obj.getDatasetKey(), null);
      for (SimpleName sn : session.getMapper(NameUsageMapper.class).sectorRoot(obj)) {
        // obj.getTargetID() must exist if not null as we validated this in the before update method
        tDao.updateParent(session, key.id(sn.getId()), obj.getTargetID(), user);
      }
    }
    return false;
  }

  private static String simpleNameID(SimpleName sn) {
    return sn == null ? null : sn.getId();
  }

  @Override
  public int delete(DSID<Integer> key, int user) {
    throw new UnsupportedOperationException("Sectors have to be deleted asynchronously through a SectorDelete job");
  }

  /**
   * A full sector deletion method that removes also associated usages.
   * This can be used in the SectorDelete jobs and elsewhere, but should not be used blindly as a replacement for a sector dao delete
   * which we disabled for good reasons.
   *
   * Note that this method does NOT deal with nested sectors and their recursive deletion!
   *
   * @param subSector flag to indicate in logs that we deleted a subsector in case of recursive deletions
   */
  public void deleteSector(DSID<Integer> sectorKey, boolean subSector) {
    try (SqlSession session = factory.openSession(true)) {
      Sector s = session.getMapper(SectorMapper.class).get(sectorKey);
      if (s == null) {
        throw new IllegalArgumentException("Sector "+sectorKey+" does not exist");
      }

      final String sectorType = subSector ? "subsector" : "sector";

      // order matters!
      for (Class<? extends SectorProcessable<?>> m : SectorProcessable.MAPPERS) {
        int count = session.getMapper(m).deleteBySector(sectorKey);
        LOG.info("Deleted {} existing {}s from {} {}", count, m.getSimpleName().replaceAll("Mapper", ""), sectorType, sectorKey);
      }

      // we don't remove any sector metric anymore to avoid previous releases to be broken
      // see https://github.com/CatalogueOfLife/backend/issues/986
      //session.getMapper(SectorImportMapper.class).delete(sectorKey);
      session.getMapper(SectorMapper.class).delete(sectorKey);
      LOG.info("Deleted {} {}", sectorType, sectorKey);
    }
  }

  /**
   * Creates missing merge sectors for the datasets of a publisher. They carry no settings of their own:
   * the "Publisher sectors" profile of the project provides them, see docs/SECTOR-SETTINGS.md.
   */
  public int createMissingMergeSectorsFromPublisher(int projectKey, int userKey, UUID publisherKey, @Nullable Set<Integer> datasetExclusion) {
    ensurePublisherProfile(projectKey, userKey);
    return createMissingMergeSectorsFromPublisher(projectKey, userKey, null, publisherKey, datasetExclusion);
  }

  /**
   * Makes sure the project has a profile for its publisher sectors, i.e. one selecting any sector publisher.
   * Without one they would merge everything from family down, see SectorSettingsResolver.MERGE_RANKS_DEFAULT.
   * An existing one is left alone, whatever it says, so curators can change it.
   */
  public void ensurePublisherProfile(int projectKey, int userKey) {
    try (SqlSession session = factory.openSession(true)) {
      var pm = session.getMapper(SectorProfileMapper.class);
      var profiles = pm.listAll(projectKey);
      if (profiles.stream().noneMatch(p -> p.getSelector().isAnySectorPublisher())) {
        var p = new SectorProfile();
        p.setDatasetKey(projectKey);
        p.setTitle("Publisher sectors");
        p.setDescription("Merge sectors of the datasets of all sector publishers");
        p.setPosition(profiles.stream().mapToInt(SectorProfile::getPosition).max().orElse(-1) + 1);
        p.getSelector().setModes(EnumSet.of(Sector.Mode.MERGE));
        p.getSelector().setAnySectorPublisher(true);
        p.getSettings().setRanks(EnumSet.copyOf(PUBLISHER_SECTOR_RANKS));
        p.applyUser(userKey);
        pm.create(p);
        LOG.info("Created the publisher sectors profile {} in project {}", p.getId(), projectKey);
      }
    }
  }

  /**
   * Creates new merge sectors for source datasets published by the given GBIF publisher key unless there is an existing one already existing
   * or the license does not allow it to be used.
   * @param projectKey the project to create sectors in
   * @param userKey the creator
   * @param ranks optional set of ranks as sector setting to use
   * @param publisherKey GBIF publisher key to scan for published datasets
   * @param datasetExclusion optional set of dataset keys to exclude. No sectors will be created for these
   * @return number of newly created sectors
   */
  public int createMissingMergeSectorsFromPublisher(int projectKey, int userKey, @Nullable Set<Rank> ranks, UUID publisherKey,
                                                    @Nullable Set<Integer> datasetExclusion) {
    LOG.info("Retrieve newly published sectors from GBIF publisher {}", publisherKey);
    int counter = 0;
    Set<Integer> datasetKeys;
    try (SqlSession session = factory.openSession(true)) {
      var dm = session.getMapper(DatasetMapper.class);
      var sm = session.getMapper(SectorMapper.class);
      datasetKeys = session.getMapper(DatasetMapper.class).keysByPublisher(publisherKey);
      // exclude some of these datasets?
      if (datasetExclusion != null) {
        for (int dk : datasetExclusion) {
          datasetKeys.remove(dk);
          // remove any potentially existing merge sectors
          var existing = sm.listByDataset(projectKey, dk, Sector.Mode.MERGE);
          if (existing != null && !existing.isEmpty()) {
            for (var s : existing) {
              LOG.info("Delete existing merge sector {} for excluded source {} from publisher {}", s, dk, publisherKey);
              sm.delete(s);
            }
          }
        }
      }
      if (datasetKeys != null) {
        final License projectLicense = dm.get(projectKey).getLicense();
        for (int sourceDatasetKey : datasetKeys) {
          var existing = sm.listByDataset(projectKey, sourceDatasetKey, null);
          if (existing == null || existing.isEmpty()) {
            // not yet existing - create a new merge sector!
            // first check if licenses are compatible
            Dataset src = dm.get(sourceDatasetKey);
            if (!License.isCompatible(src.getLicense(), projectLicense)) {
              LOG.warn("License {} of source {} from publisher {} is not compatible with license {} of project {}. Do not create any sector for: {}", src.getLicense(), src.getKey(), publisherKey, projectLicense, projectKey, src.getTitle());
              continue;
            }
            // make sure we have imported the dataset at least once
            if (src.getAttempt() == null || src.getAttempt() < 1) {
              LOG.debug("Source {} from publisher {} has never been imported before: {}", src.getKey(), publisherKey, src.getTitle());
              continue;
            }
            Sector s = new Sector();
            s.setDatasetKey(projectKey);
            s.setSubjectDatasetKey(sourceDatasetKey);
            s.setMode(Sector.Mode.MERGE);
            s.getSettings().setRanks(ranks);
            s.applyUser(userKey);
            sm.create(s);
            counter++;
          }
        }
      }
    }
    return counter;
  }
}
