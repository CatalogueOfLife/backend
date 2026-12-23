package life.catalogue.resources.matching.gbif;

import life.catalogue.api.model.DSID;
import life.catalogue.api.vocab.Environment;
import life.catalogue.db.mapper.NameUsageMapper;

import java.util.Set;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;

/**
 * Reads what GBIF's match tells beyond the matcher store live from the database of a server that has one.
 */
public class PgGbifSources implements GbifSources {
  private final SqlSessionFactory factory;
  private final int datasetKey;

  public PgGbifSources(SqlSessionFactory factory, int datasetKey) {
    this.factory = factory;
    this.datasetKey = datasetKey;
  }

  @Override
  public Set<Environment> environments(String usageId) {
    try (SqlSession session = factory.openSession()) {
      var info = session.getMapper(NameUsageMapper.class).getTaxonInfo(DSID.of(datasetKey, usageId));
      return info == null || info.getEnvironments() == null ? Set.of() : info.getEnvironments();
    }
  }
}
