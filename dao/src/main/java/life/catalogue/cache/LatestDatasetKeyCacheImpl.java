package life.catalogue.cache;

import life.catalogue.api.model.Page;
import life.catalogue.api.model.ReleaseAttempt;
import life.catalogue.api.search.DatasetSearchRequest;
import life.catalogue.api.vocab.DatasetOrigin;
import life.catalogue.api.vocab.Datasets;
import life.catalogue.dao.DatasetInfoCache;
import life.catalogue.db.mapper.DatasetMapper;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.google.common.annotations.VisibleForTesting;

import jakarta.ws.rs.NotFoundException;

/**
 * Cache that listens to dataset changes and provides the latest dataset keys for project releases
 * and specific release attempts.
 */
public class LatestDatasetKeyCacheImpl implements LatestDatasetKeyCache {
  private static final Logger LOG = LoggerFactory.getLogger(LatestDatasetKeyCacheImpl.class);
  private final static int MAX_SIZE = 1000;
  private SqlSessionFactory factory;
  private final LoadingCache<Integer, Integer> latestRelease = Caffeine.newBuilder()
                                                                       .maximumSize(MAX_SIZE)
                                                                       .expireAfterWrite(1, TimeUnit.HOURS)
                                                                       .build(k -> lookupLatest(k, false, false));
  private final LoadingCache<Integer, Integer> latestXRelease = Caffeine.newBuilder()
                                                                        .maximumSize(MAX_SIZE)
                                                                        .expireAfterWrite(1, TimeUnit.HOURS)
                                                                        .build(k -> lookupLatest(k, false, true));
  private final LoadingCache<Integer, Integer> latestCandidate = Caffeine.newBuilder()
                                                                         .maximumSize(MAX_SIZE)
                                                                         .expireAfterWrite(1, TimeUnit.HOURS)
                                                                         .build(k -> lookupLatest(k, true, false));
  private final LoadingCache<Integer, Integer> latestXCandidate = Caffeine.newBuilder()
                                                                          .maximumSize(MAX_SIZE)
                                                                          .expireAfterWrite(1, TimeUnit.HOURS)
                                                                          .build(k -> lookupLatest(k, true, true));
  private final Map<ColSuffix, LoadingCache<Integer, Integer>> colReleases = new EnumMap<>(ColSuffix.class);
  private final LoadingCache<UUID, Integer> gbif2clb = Caffeine.newBuilder()
                                                                         .maximumSize(MAX_SIZE)
                                                                         .build(this::lookupByGbif);

  private final LoadingCache<ReleaseAttempt, Integer> releaseAttempt = Caffeine.newBuilder()
                                                                               .maximumSize(MAX_SIZE)
                                                                               .expireAfterWrite(30, TimeUnit.DAYS)
                                                                               .build(this::lookupAttempt);


  public LatestDatasetKeyCacheImpl(SqlSessionFactory factory) {
    this.factory = factory;
    for (ColSuffix suffix : ColSuffix.values()) {
      colReleases.put(suffix, Caffeine.newBuilder()
                                      .maximumSize(100)
                                      .build(y -> lookupColRelease(y, suffix)));
    }
  }

  @Override
  public void setSqlSessionFactory(SqlSessionFactory factory) {
    this.factory = factory;
  }

  @Override
  @Nullable
  public Integer getLatestRelease(int projectKey, boolean extended) {
    return extended ? latestXRelease.get(projectKey): latestRelease.get(projectKey);
  }

  @Override
  @Nullable
  public Integer getLatestReleaseCandidate(int projectKey, boolean extended) {
    return extended ? latestXCandidate.get(projectKey): latestCandidate.get(projectKey);
  }

  @Override
  @Nullable
  public Integer getReleaseByAttempt(int projectKey, int attempt) {
    return releaseAttempt.get(new ReleaseAttempt(projectKey, attempt));
  }

  @Override
  public @Nullable Integer getColRelease(int year, int month, ColSuffix suffix) {
    int key = year * 100 + month;
    return colReleases.get(suffix).get(key);
  }

  @Override
  public @Nullable Integer getDatasetKeyByGbif(UUID gbif) {
    return gbif2clb.get(gbif);
  }

  /**
   * Returns true of the given dataset key is the last release of its kind (regular or extended) of the project.
   * A deleted release never is, which is what the DOI of a just deleted release needs to know to point back to
   * ChecklistBank.
   */
  @Override
  public boolean isLatestRelease(int datasetKey) {
    var info = DatasetInfoCache.CACHE.info(datasetKey, true);
    if (!info.deleted && info.origin.isRelease() && info.sourceKey != null) {
      boolean extended = info.origin == DatasetOrigin.XRELEASE;
      return Objects.equals(getLatestRelease(info.sourceKey, extended), datasetKey);
    }
    return false;
  }

  /**
   * @param projectKey a dataset key that is known to exist and point to a managed dataset
   * @return dataset key for the latest release of a project or null in case no release exists
   */
  private Integer lookupLatest(int projectKey, boolean candidate, boolean extended) throws NotFoundException {
    try (SqlSession session = factory.openSession()) {
      DatasetMapper dm = session.getMapper(DatasetMapper.class);
      DatasetOrigin origin = extended ? DatasetOrigin.XRELEASE : DatasetOrigin.RELEASE;
      return dm.latestRelease(projectKey, !candidate, origin);
    }
  }

  private Integer lookupAttempt(ReleaseAttempt release) throws NotFoundException {
    try (SqlSession session = factory.openSession()) {
      DatasetMapper dm = session.getMapper(DatasetMapper.class);
      return dm.releaseAttempt(release.projectKey, release.attempt);
    }
  }

  private Integer lookupByGbif(UUID gbif) {
    try (SqlSession session = factory.openSession()) {
      return session.getMapper(DatasetMapper.class).getKeyByGBIF(gbif);
    }
  }

  /**
   * @param suffix appended after a space, none if null
   */
  @VisibleForTesting
  static String colReleaseAlias(int year, int month, @Nullable String suffix) {
    StringBuilder alias = new StringBuilder();
    alias.append("COL");
    alias.append(String.format("%02d", year));
    if (month > 0) {
      alias.append(".");
      alias.append(month);
    }
    if (suffix != null) {
      alias.append(" ");
      alias.append(suffix);
    }
    return alias.toString();
  }

  /**
   * Looks a COL release up by its alias. A suffixed alias first looks for releases carrying the suffix and then for
   * a bare alias of a release of that kind: COL swapped its naming with the annual release 2026, so COL26.5 is a base
   * release and COL26.5 XR its extended release, but COL27.5 is an extended release and COL27.5 Base its base release.
   */
  private Integer lookupColRelease(int key, ColSuffix suffix) {
    int year = key / 100;
    int month = key % 100;
    for (String sfx : suffix.suffixes) {
      Integer releaseKey = lookupColRelease(colReleaseAlias(year, month, sfx), true, null);
      if (releaseKey != null) {
        return releaseKey;
      }
    }
    DatasetOrigin origin = switch (suffix) {
      case NONE -> null;
      case XR -> DatasetOrigin.XRELEASE;
      case BASE -> DatasetOrigin.RELEASE;
    };
    // the annual editions before 2021 are external datasets with a bare alias
    return lookupColRelease(colReleaseAlias(year, month, null), year >= 21 || suffix != ColSuffix.NONE, origin);
  }

  /**
   * @param releasedFromCol true to search the COL releases, which includes the old COL editions imported as external
   *                        datasets with a suffixed alias, false to search the external datasets
   * @param origin if given only releases of that origin are found
   */
  private Integer lookupColRelease(String alias, boolean releasedFromCol, @Nullable DatasetOrigin origin) {
    try (SqlSession session = factory.openSession()) {
      DatasetMapper dm = session.getMapper(DatasetMapper.class);
      DatasetSearchRequest req = new DatasetSearchRequest();
      req.setAlias(alias);
      req.setPrivat(false);
      if (releasedFromCol) {
        req.setReleasedFrom(Datasets.COL);
        if (origin != null) {
          req.setOrigin(List.of(origin));
        }
      } else {
        // external datasets
        req.setOrigin(List.of(DatasetOrigin.EXTERNAL));
      }
      var resp = dm.search(req, null, new Page());
      if (resp != null && !resp.isEmpty()) {
        if (resp.size() > 1) {
          LOG.warn("Multiple public releases found with alias {}", alias);
        }
        return resp.get(0).getKey();
      }
      return null;
    }
  }

  /**
   * Refreshes the latest release(candidate) cache for a given project
   */
  @Override
  public void refresh(int projectKey) {
    latestRelease.refresh(projectKey);
    latestCandidate.refresh(projectKey);
    latestXRelease.refresh(projectKey);
    latestXCandidate.refresh(projectKey);
  }

  @Override
  public void clear() {
    latestRelease.invalidateAll();
    latestCandidate.invalidateAll();
    latestXRelease.invalidateAll();
    latestXCandidate.invalidateAll();
    colReleases.values().forEach(LoadingCache::invalidateAll);
    gbif2clb.invalidateAll();
    releaseAttempt.invalidateAll();
  }
}
