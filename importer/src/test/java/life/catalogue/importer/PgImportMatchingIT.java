package life.catalogue.importer;

import life.catalogue.api.model.DSID;
import life.catalogue.api.model.Identifier;
import life.catalogue.api.vocab.DataFormat;
import life.catalogue.api.vocab.Issue;
import life.catalogue.api.vocab.Setting;
import life.catalogue.common.tax.AuthorshipNormalizer;
import life.catalogue.config.MatchingConfig;
import life.catalogue.db.mapper.TaxonMapper;
import life.catalogue.db.mapper.VerbatimRecordMapper;
import life.catalogue.junit.SqlSessionFactoryRule;
import life.catalogue.matching.UsageMatcher;
import life.catalogue.matching.UsageMatcherFactory;
import life.catalogue.matching.nidx.NameIndexFactory;
import life.catalogue.matching.nidx.NamesIndexConfig;

import java.util.List;

import org.apache.ibatis.session.SqlSession;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Cross dataset matching during an import, i.e. {@link Setting#ADD_IDENTIFIERS_FROM}.
 */
public class PgImportMatchingIT extends PgImportITBase {

  /**
   * https://github.com/CatalogueOfLife/backend/issues/1565
   *
   * The target holds two Ricinus genus homonyms, a plant and a chewing louse. The source carries the bare
   * canonical name without authorship, so the two homonyms can only be told apart by the classification -
   * which places the source name in Plantae. The match must therefore not be ambiguous.
   */
  @Test
  public void ambiguousGenusResolvedByClassification() throws Exception {
    // the match target with both Ricinus homonyms
    normalizeAndImport(DataFormat.TEXT_TREE, 6);
    final int targetKey = dataset.getKey();

    // the source, matched against the target above
    dataset = newDataset();
    dataset.put(Setting.ADD_IDENTIFIERS_FROM, String.valueOf(targetKey));
    matcherFactory = postgresMatcherFactory();
    normalizeAndImport(DataFormat.TEXT_TREE, 7);
    final int sourceKey = dataset.getKey();

    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession()) {
      vMapper = session.getMapper(VerbatimRecordMapper.class);
      var tm = session.getMapper(TaxonMapper.class);

      var ricinus = tm.get(DSID.of(sourceKey, "gen"));
      assertNoIssue(ricinus, Issue.MATCHING_AMBIGUOUS);
      assertEquals(List.of(new Identifier("clb" + targetKey, "ricinus-plant")), ricinus.getIdentifier());
    }
  }

  /**
   * https://github.com/CatalogueOfLife/backend/issues/1720
   *
   * An informal group below an autonym, which the source declares as a name of type other: Archis lists
   * <code>Prunus domestica subsp. domestica (Gro-10)</code>. Its stored name is not parsed and has a names index id of
   * its own, but the import parsed the label again for matching, read the autonym and gave the group the identifier of
   * the autonym. Matched with its own names index id, it only finds the autonym as a higher rank.
   *
   * A genus without any classification is ambiguous between the two Ricinus homonyms. The issue is flagged, but the
   * usage the matcher picked is no identifier of it.
   */
  @Test
  public void declaredNameTypeAndAmbiguousMatchGetNoIdentifier() throws Exception {
    normalizeAndImport(DataFormat.TEXT_TREE, 13);
    final int targetKey = dataset.getKey();

    dataset = newDataset();
    dataset.put(Setting.ADD_IDENTIFIERS_FROM, String.valueOf(targetKey));
    matcherFactory = postgresMatcherFactory();
    normalizeAndImport(DataFormat.TEXT_TREE, 12);
    final int sourceKey = dataset.getKey();

    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession()) {
      vMapper = session.getMapper(VerbatimRecordMapper.class);
      var tm = session.getMapper(TaxonMapper.class);

      var autonym = tm.get(DSID.of(sourceKey, "ssp"));
      assertEquals(List.of(new Identifier("clb" + targetKey, "domestica-domestica")), autonym.getIdentifier());

      var group = tm.get(DSID.of(sourceKey, "grp"));
      assertTrue("the group declared as other must not get the identifier of the autonym: " + group.getIdentifier(),
        group.getIdentifier() == null || group.getIdentifier().isEmpty());
      assertIssue(group, Issue.MATCHING_HIGHERRANK);

      var ricinus = tm.get(DSID.of(sourceKey, "ricinus"));
      assertIssue(ricinus, Issue.MATCHING_AMBIGUOUS);
      assertTrue("an ambiguous match must not add an identifier: " + ricinus.getIdentifier(),
        ricinus.getIdentifier() == null || ricinus.getIdentifier().isEmpty());
    }
  }

  /**
   * A factory handing out matchers reading the target dataset live from postgres,
   * so tests do not need to build a persistent matcher store on disk.
   */
  private UsageMatcherFactory postgresMatcherFactory() {
    var ni = NameIndexFactory.build(NamesIndexConfig.memory(1024), SqlSessionFactoryRule.getSqlSessionFactory(), AuthorshipNormalizer.INSTANCE).started();
    return new UsageMatcherFactory(new MatchingConfig(), ni, SqlSessionFactoryRule.getSqlSessionFactory(), null) {
      @Override
      public UsageMatcher get(int datasetKey) {
        return postgres(datasetKey);
      }
    };
  }
}
