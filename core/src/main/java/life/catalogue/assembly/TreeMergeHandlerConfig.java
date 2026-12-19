package life.catalogue.assembly;

import life.catalogue.api.model.*;
import life.catalogue.api.util.ObjectUtils;
import life.catalogue.api.vocab.Origin;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.basgroup.SectorPriority;
import life.catalogue.db.mapper.NameMapper;
import life.catalogue.db.mapper.NameUsageMapper;
import life.catalogue.db.mapper.TaxonMapper;
import life.catalogue.matching.UsageMatcher;
import life.catalogue.release.XReleaseConfig;

import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.Rank;

import java.util.*;

import javax.annotation.Nullable;

import org.apache.commons.lang3.StringUtils;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class TreeMergeHandlerConfig {
  private static final Logger LOG = LoggerFactory.getLogger(TreeMergeHandlerConfig.class);
  private final  SqlSessionFactory factory;
  public final XReleaseConfig xCfg;
  public final @Nullable Taxon incertae;
  public final int datasetKey;
  public final int user;
  // resolved usage ids of the protected group root taxa in the sync target dataset
  private final Set<String> protectedUsageIds = new HashSet<>();
  private UnavailableNames unavailableNames;
  private SectorPriority sectorPriority;

  public TreeMergeHandlerConfig(SqlSessionFactory factory, XReleaseConfig rcfg, int datasetKey, int user) {
    this.factory = factory;
    this.xCfg = rcfg == null ? new XReleaseConfig() : rcfg;
    this.datasetKey = datasetKey;
    this.user = user;
    incertae = createIncertaeSedisRoot();
    resolveProtectedGroups();
  }

  /**
   * Resolves the configured protected groups to their accepted usage in the sync target dataset.
   * Each protected taxon must exist, be accepted and unique - the release fails otherwise.
   * The resolved root ids are used to shield the entire subtree of each group from any merge changes.
   * A warning is logged for every protected group.
   */
  private void resolveProtectedGroups() {
    if (xCfg.protectedGroups == null || xCfg.protectedGroups.isEmpty()) {
      return;
    }
    try (SqlSession session = factory.openSession(true)) {
      var num = session.getMapper(NameUsageMapper.class);
      for (var entry : xCfg.protectedGroups.entrySet()) {
        final Rank rank = entry.getKey();
        if (rank == null || entry.getValue() == null) {
          throw new IllegalArgumentException("Protected group requires a rank and at least one scientific name, but got: " + rank + " / " + entry.getValue());
        }
        for (String name : entry.getValue()) {
          if (StringUtils.isBlank(name)) {
            throw new IllegalArgumentException("Protected group of rank " + rank + " contains a blank scientific name");
          }
          // find all usages by canonical name & rank, regardless of status, then keep only accepted taxa
          SimpleName taxon = null;
          int taxonCount = 0;
          for (var sn : num.findSimple(datasetKey, null, null, rank, name.trim())) {
            if (sn.getStatus() != null && sn.getStatus().isTaxon()) {
              taxon = sn;
              taxonCount++;
            }
          }
          if (taxonCount == 0) {
            throw new IllegalArgumentException("Protected group " + rank + " " + name + " does not exist as an accepted taxon in dataset " + datasetKey);
          }
          if (taxonCount > 1) {
            throw new IllegalArgumentException("Protected group " + rank + " " + name + " is not unique. Found " + taxonCount + " accepted taxa in dataset " + datasetKey);
          }
          protectedUsageIds.add(taxon.getId());
          LOG.warn("Protect {} {} [{}] and its entire subtree from any merge sync updates or inserts", rank, name, taxon.getId());
        }
      }
    }
  }

  /**
   * @return the unavailable bare names of the sync target up to the configured maximum rank, loaded when first asked
   * for and shared by all merges using this config, which add the ones they copy.
   */
  public synchronized UnavailableNames unavailableNames() {
    if (unavailableNames == null) {
      unavailableNames = UnavailableNames.load(factory, datasetKey, xCfg.unavailableNamesMaxRank);
    }
    return unavailableNames;
  }

  /**
   * @return the sector priorities of the given project, loaded when first asked for
   */
  public synchronized SectorPriority sectorPriority(int projectKey) {
    if (sectorPriority == null) {
      sectorPriority = new SectorPriority(projectKey, factory);
    }
    return sectorPriority;
  }

  public boolean hasProtectedGroups() {
    return !protectedUsageIds.isEmpty();
  }

  /**
   * @return true if the given usage id is the root of a protected group
   */
  public boolean isProtectedRoot(String usageId) {
    return protectedUsageIds.contains(usageId);
  }

  private @Nullable Taxon createIncertaeSedisRoot() {
    // cached taxon existing? The same config will be reused many times in an XRelease
    if (xCfg.incertaeSedis != null) {
      String pID = null;
      if (xCfg.incertaeSedis.getClassification() != null) {
        var parents = new ArrayList<>(xCfg.incertaeSedis.getClassification());
        Collections.reverse(parents);
        for (var sn : parents) {
          Taxon p = lookupOrCreateTaxon(sn, pID, true);
          pID = p.getId();
        }
      }
      return lookupOrCreateTaxon(xCfg.incertaeSedis, pID, false);
    }
    return null;
  }

  private Taxon lookupOrCreateTaxon(SimpleName sn, String parentID, boolean classification) {
    // lookup existing name
    try (SqlSession session = factory.openSession(true)) {
      TaxonMapper tm = session.getMapper(TaxonMapper.class);
      var existing = session.getMapper(NameUsageMapper.class).findSimpleSN(datasetKey, sn);
      if (!existing.isEmpty()) {
        var ex = existing.get(0);
        LOG.info("Use existing taxon {} for incertae sedis {}", ex, classification ? "classificaton" : "taxon");
        return tm.get(ex.toDSID(datasetKey));

      } else {
        LOG.info("Create new taxon {} for incertae sedis {}", sn, classification ? "classificaton" : "taxon");
        Name n = new Name(sn);
        n.setDatasetKey(datasetKey);
        n.setId(UUID.randomUUID().toString());
        n.setOrigin(Origin.OTHER);
        n.setType(NameType.PLACEHOLDER);
        n.applyUser(user);

        Taxon t = new Taxon(n);
        t.setDatasetKey(datasetKey);
        // only create new id if not configured
        t.setId(ObjectUtils.coalesce(sn.getId(), UUID.randomUUID().toString()));
        t.setParentId(parentID);
        t.setStatus(TaxonomicStatus.PROVISIONALLY_ACCEPTED);
        t.setOrigin(Origin.OTHER);
        t.applyUser(user);

        session.getMapper(NameMapper.class).create(n);
        tm.create(t);
        return t;
      }
    }
  }

  public boolean hasIncertae() {
    return incertae != null;
  }
}
