package life.catalogue.dao;

import life.catalogue.api.model.*;
import life.catalogue.api.vocab.NomRelType;
import life.catalogue.api.vocab.NomStatus;
import life.catalogue.api.vocab.Setting;
import life.catalogue.db.mapper.*;
import life.catalogue.es.indexing.NameUsageIndexService;
import life.catalogue.matching.nidx.NameIndex;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import javax.annotation.Nullable;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;

import jakarta.validation.Validator;

public class NameDao extends SectorEntityDao<Name, NameMapper> {
  
  @SuppressWarnings("unused")
  private static final Logger LOG = LoggerFactory.getLogger(NameDao.class);
  private final NameUsageIndexService indexService;
  private final NameIndex nameIndex;

  public NameDao(SqlSessionFactory factory, NameUsageIndexService indexService, NameIndex nameIndex, Validator validator) {
    super(false, factory, Name.class, NameMapper.class, validator);
    this.indexService = indexService;
    this.nameIndex = nameIndex;
  }

  public ResultPage<Name> search(int datasetKey, NameMapper.NameSearchRequest filter, Page page) {
    Page p = page == null ? new Page() : page;
    try (SqlSession session = factory.openSession()) {
      var mapper = session.getMapper(mapperClass);
      var result = mapper.search(datasetKey, filter, p);
      return new ResultPage<>(p, result, () -> mapper.count(datasetKey));
    }
  }

  public void createRelation(Name from, NomRelType type, Name to, int user) {
    Preconditions.checkArgument(from.getDatasetKey().equals(to.getDatasetKey()));
    createRelation(from.getDatasetKey(), from.getId(), type, to.getId(), user);
  }

  public void createRelation(int datasetKey, String nameID, NomRelType type, String relatedNameID, int user) {
    try (SqlSession session = factory.openSession(true)) {
      NameRelationMapper nrm = session.getMapper(NameRelationMapper.class);

      NameRelation rel = new NameRelation();
      rel.setDatasetKey(datasetKey);
      rel.applyUser(user);
      rel.setNameId(nameID);
      rel.setRelatedNameId(relatedNameID);
      rel.setType(type);
      nrm.create(rel);
    }
  }

  private void updateUsageIndex(Name n, SqlSession session) {
    var num = session.getMapper(NameUsageMapper.class);
    for (String uid : num.listUsageIDsByNameID(n.getDatasetKey(), n.getId())) {
      indexService.update(n.getDatasetKey(), uid);
    }
  }

  @Override
  protected boolean createAfter(Name n, int user, NameMapper mapper, SqlSession session) {
    updateUsageIndex(n, session);
    // create name match, but never an empty one
    NameMatch m = nameIndex.match(n, true, false);
    if (m.getNidx() != null) {
      session.getMapper(NameMatchMapper.class).create(n, n.getSectorKey(), m.getNidx());
    }
    n.applyMatch(m);
    return true;
  }

  @Override
  protected boolean updateAfter(Name n, Name old, int user, NameMapper mapper, SqlSession session, boolean keepSessionOpen) {
    updateUsageIndex(n, session);
    // update name match
    NameMatch m = nameIndex.match(n, true, false);
    session.getMapper(NameMatchMapper.class).persist(n, n.getSectorKey(), m.getNidx());
    n.applyMatch(m);
    return true;
  }

  public Name getBasionym(DSID<String> key) {
    return getBasionym(factory, key);
  }

  public static Name getBasionym(SqlSessionFactory factory, DSID<String> key) {
    try (SqlSession session = factory.openSession(false)) {
      NameRelationMapper rm = session.getMapper(NameRelationMapper.class);
      List<NameRelation> rels = rm.listByType(key, NomRelType.BASIONYM);
      if (rels.size() == 1) {
        NameMapper nm = session.getMapper(NameMapper.class);
        return nm.get(new DSIDValue<>(key.getDatasetKey(), rels.get(0).getRelatedNameId()));
      } else if (rels.size() > 1) {
        throw new IllegalStateException("Multiple basionyms found for name " + key.getId());
      }
    }
    return null;
  }

  public ResultPage<Name> listOrphans(int datasetKey, @Nullable LocalDateTime before, @Nullable Page page) {
    Page p = page == null ? new Page() : page;
    try (SqlSession session = factory.openSession()) {
      NameMapper nm = session.getMapper(NameMapper.class);
      List<Name> result = nm.listOrphans(datasetKey, before, p);
      return new ResultPage<>(p, result, () -> page.getLimit()+1);
    }
  }

  public int deleteOrphans(int datasetKey, @Nullable LocalDateTime before, int userKey) {
    // a project that copies the unavailable bare names of its sources keeps them, they belong to a sector
    final boolean keepUnavailable;
    try (SqlSession session = factory.openSession()) {
      var settings = session.getMapper(DatasetMapper.class).getSettings(datasetKey);
      keepUnavailable = settings != null && settings.isEnabled(Setting.UNAVAILABLE_BARE_NAMES);
    }
    return deleteOrphans(datasetKey, before, userKey, keepUnavailable);
  }

  /**
   * @param keepUnavailable if true the unavailable bare names a sector sync copied are kept,
   *                        see Setting.UNAVAILABLE_BARE_NAMES and BareName.UNAVAILABLE_STATUS
   */
  public int deleteOrphans(int datasetKey, @Nullable LocalDateTime before, int userKey, boolean keepUnavailable) {
    final int cnt;
    final Set<NomStatus> keepStatus = keepUnavailable ? BareName.UNAVAILABLE_STATUS : Set.of();
    LOG.info("Remove orphaned names data from dataset {}{}", datasetKey,
      keepUnavailable ? ", keeping the unavailable bare names of sectors" : "");
    try (SqlSession session = factory.openSession(false)) {
      cnt = deleteOrphans(session, datasetKey, before, keepStatus, userKey);
      session.commit();
    }
    // also remove from ES
    int cnt2 = indexService.deleteBareNames(datasetKey, keepStatus);
    LOG.info("Removed {} bare names from ES index for dataset {}", cnt2, datasetKey);
    return cnt;
  }

  /**
   * Deletes the orphan names of a dataset in the given transaction, the matches, relations and type material links
   * of each name before the name itself: prod has foreign keys that are checked immediately, not deferred as
   * dbschema.sql declares them, see XRelease 672 of COL. The orphans are found once, as the anti join on the usages
   * is the expensive part. Afterwards the matches, relations and type material that were already dangling are removed
   * too, as prod lacks most foreign keys on the partitioned tables.
   *
   * @return number of deleted names
   */
  @VisibleForTesting
  static int deleteOrphans(SqlSession session, int datasetKey, @Nullable LocalDateTime before, Set<NomStatus> keepStatus, int userKey) {
    var nm = session.getMapper(NameMapper.class);
    var nrm = session.getMapper(NameRelationMapper.class);
    var tmm = session.getMapper(TypeMaterialMapper.class);
    var nmm = session.getMapper(NameMatchMapper.class);

    nm.createOrphanTable();
    final int orphans = nm.addOrphans(datasetKey, before, keepStatus);
    nm.analyzeOrphanTable();
    LOG.info("Found {} orphan names in dataset {}", orphans, datasetKey);

    int matches = nmm.deleteOrphanTableNames(datasetKey);
    int rels = nrm.deleteOrphanTableNames(datasetKey);
    int types = tmm.deleteOrphanTableNames(datasetKey);
    LOG.info("Removed {} name matches, {} name relations and {} type material links of orphan names from dataset {}",
      matches, rels, types, datasetKey);
    final int cnt = nm.deleteOrphanTableNames(datasetKey);
    LOG.info("Removed {} orphan names from dataset {} by user {}", cnt, datasetKey, userKey);

    // what was dangling already
    rels = nrm.deleteOrphans(datasetKey, before);
    types = tmm.deleteOrphans(datasetKey, before);
    matches = nmm.deleteOrphans(datasetKey);
    LOG.info("Removed {} dangling name relations, {} type materials without names and {} dangling name matches from dataset {}",
      rels, types, matches, datasetKey);
    return cnt;
  }

  /**
   * Lists all homotypic names based on name relations for a given name.
   * The given "start" name is included from the result.
   */
  public List<Name> homotypicGroup(DSID<String> key) {
    try (SqlSession session = factory.openSession(false)) {
      NameRelationMapper nrm = session.getMapper(NameRelationMapper.class);
      var ids = nrm.listRelatedNameIDs(key, NomRelType.HOMOTYPIC_RELATIONS);
      ids.remove(key.getId());
      if (!ids.isEmpty()) {
        NameMapper nm = session.getMapper(NameMapper.class);
        return nm.listByIds(key.getDatasetKey(), Set.copyOf(ids));
      }
      return Collections.emptyList();
    }
  }
  
  /**
   * Lists all relations for a given name and type
   */
  public List<NameRelation> relations(DSID<String> key, NomRelType type) {
    try (SqlSession session = factory.openSession(false)) {
      NameRelationMapper rm = session.getMapper(NameRelationMapper.class);
      return rm.listByType(key, type);
    }
  }
  
  /**
   * Lists all relations for a given name
   */
  public List<NameRelation> relations(DSID<String> key) {
    return relations(key, false);
  }

  /**
   * Lists all relations of a given name, or with inverse=true all relations of other names pointing to it
   */
  public List<NameRelation> relations(DSID<String> key, boolean inverse) {
    try (SqlSession session = factory.openSession(false)) {
      NameRelationMapper rm = session.getMapper(NameRelationMapper.class);
      return inverse ? rm.listByRelatedName(key) : rm.listByName(key);
    }
  }
  
}
