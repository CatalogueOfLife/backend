package life.catalogue.release;

import life.catalogue.api.model.DSID;
import life.catalogue.api.model.SimpleNameCached;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.common.tax.AuthorshipNormalizer;
import life.catalogue.db.mapper.NameUsageMapper;
import life.catalogue.matching.Equality;
import life.catalogue.matching.UsageMatcher;
import life.catalogue.matching.authorship.AuthorComparator;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.apache.commons.lang3.StringUtils;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A name that is a synonym of several accepted names is an ambiguous synonym, a pro parte synonym mostly.
 * Sources often list such names as plain synonyms under each accepted name, WFO the family Blepharocaryaceae under
 * Anacardiaceae and Thyrsodieae for example, and merges add more copies.
 * This marks every plain synonym of a release as an ambiguous synonym if another synonym of a different accepted name
 * shares its names index id, rank and nomenclatural code and has an equal authorship, or both have none.
 * Names without a code are left alone, as homonyms of different codes are no ambiguity.
 * See https://github.com/CatalogueOfLife/backend/issues/1378
 */
public class AmbiguousSynonymMarker {
  private static final Logger LOG = LoggerFactory.getLogger(AmbiguousSynonymMarker.class);
  private static final AuthorComparator AUTHOR_COMPARATOR = new AuthorComparator(AuthorshipNormalizer.INSTANCE);
  private static final int BATCH_SIZE = 1000;

  private final SqlSessionFactory factory;
  private final int datasetKey;
  private final int user;

  public AmbiguousSynonymMarker(SqlSessionFactory factory, int datasetKey, int user) {
    this.factory = factory;
    this.datasetKey = datasetKey;
    this.user = user;
  }

  /**
   * @return the number of synonyms changed to ambiguous synonyms
   */
  public int mark() {
    final List<SimpleNameCached> candidates;
    try (SqlSession session = factory.openSession()) {
      candidates = session.getMapper(NameUsageMapper.class).listSharedSynonyms(datasetKey);
    }
    LOG.info("Check {} synonyms sharing their name with synonyms of other accepted names in dataset {}", candidates.size(), datasetKey);
    final List<String> ambiguous = new ArrayList<>();
    // the candidates come ordered by names index id, rank and code
    List<SimpleNameCached> group = new ArrayList<>();
    for (var u : candidates) {
      if (!group.isEmpty() && !sameGroup(group.getFirst(), u)) {
        ambiguous.addAll(ambiguous(group));
        group = new ArrayList<>();
      }
      group.add(u);
    }
    ambiguous.addAll(ambiguous(group));

    try (SqlSession session = factory.openSession(false)) {
      var num = session.getMapper(NameUsageMapper.class);
      int counter = 0;
      for (var id : ambiguous) {
        num.updateStatus(DSID.of(datasetKey, id), TaxonomicStatus.AMBIGUOUS_SYNONYM, user);
        if (++counter % BATCH_SIZE == 0) {
          session.commit();
        }
      }
      session.commit();
    }
    LOG.info("Changed {} synonyms to ambiguous synonyms in dataset {}", ambiguous.size(), datasetKey);
    return ambiguous.size();
  }

  private static boolean sameGroup(SimpleNameCached u1, SimpleNameCached u2) {
    return Objects.equals(u1.getNamesIndexId(), u2.getNamesIndexId()) && u1.getRank() == u2.getRank() && u1.getCode() == u2.getCode();
  }

  /**
   * @param group synonyms sharing names index id, rank and code
   * @return the ids of the plain synonyms in the group with an equal name under another accepted name
   */
  static List<String> ambiguous(List<SimpleNameCached> group) {
    List<String> ids = new ArrayList<>();
    for (var u : group) {
      if (u.getStatus() != TaxonomicStatus.SYNONYM) continue;
      for (var other : group) {
        if (other != u && !Objects.equals(u.getParent(), other.getParent()) && equalAuthorship(u, other)) {
          ids.add(u.getId());
          break;
        }
      }
    }
    return ids;
  }

  private static boolean equalAuthorship(SimpleNameCached u1, SimpleNameCached u2) {
    boolean a1 = StringUtils.isNotBlank(u1.getAuthorship());
    boolean a2 = StringUtils.isNotBlank(u2.getAuthorship());
    if (!a1 || !a2) {
      return !a1 && !a2;
    }
    return AUTHOR_COMPARATOR.compare(UsageMatcher.parseSciName(u1), UsageMatcher.parseSciName(u2)) == Equality.EQUAL;
  }
}
