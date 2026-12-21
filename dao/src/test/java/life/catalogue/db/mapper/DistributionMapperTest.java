package life.catalogue.db.mapper;

import static org.junit.Assert.assertEquals;
import org.junit.Test;
import java.util.HashMap;
import java.util.Map;
import life.catalogue.api.model.Taxon;
import life.catalogue.api.vocab.ThreatStatus;
import life.catalogue.api.TestEntityGenerator;
import life.catalogue.api.model.Distribution;
import life.catalogue.api.vocab.*;
import life.catalogue.api.vocab.area.Area;
import life.catalogue.api.vocab.area.GenericArea;
import life.catalogue.api.vocab.area.Gazetteer;

import java.util.ArrayList;
import java.util.List;

/**
 *
 */
public class DistributionMapperTest extends TaxonExtensionMapperTest<Distribution, DistributionMapper> {

	public DistributionMapperTest() {
		super(DistributionMapper.class);
	}

  /**
   * One threat status per taxon, NOT_EVALUATED ignored. A taxon with several is left out as ambiguous.
   */
  @Test
  public void processThreatStatus() throws Exception {
    var vu = TestEntityGenerator.newTaxon(3);
    var amb = TestEntityGenerator.newTaxon(3);
    var none = TestEntityGenerator.newTaxon(3);
    for (var t : List.of(vu, amb, none)) {
      insertTaxon(t);
    }
    threat(vu, ThreatStatus.VULNERABLE, "Europe");
    threat(vu, ThreatStatus.VULNERABLE, "Asia");
    threat(vu, ThreatStatus.NOT_EVALUATED, "Africa");
    threat(amb, ThreatStatus.ENDANGERED, "Europe");
    threat(amb, ThreatStatus.CRITICALLY_ENDANGERED, "Asia");
    threat(none, null, "Europe");
    commit();

    Map<String, ThreatStatus> found = new HashMap<>();
    mapper().processThreatStatus(vu.getDatasetKey()).forEach(ts -> found.put(ts.getTaxonId(), ts.getStatus()));
    assertEquals(Map.of(vu.getId(), ThreatStatus.VULNERABLE), found);
  }

  private void threat(Taxon t, ThreatStatus status, String area) {
    Distribution d = new Distribution();
    d.copyArea(new GenericArea(area));
    d.setThreatStatus(status);
    d.setDatasetKey(t.getDatasetKey());
    mapper().create(TestEntityGenerator.setUserDate(d), t.getId());
  }
	
	@Override
	List<Distribution> createTestEntities() {
		List<Distribution> ds = new ArrayList<>();
		for (Gazetteer g : Gazetteer.values()) {
			for (var em : EstablishmentMeans.values()) {
				Distribution d = new Distribution();
				Area area = new GenericArea(g, "1234");
				if (g == Gazetteer.TEXT) {
          area = new GenericArea("Europe");
        }
				d.copyArea(area);
				d.setEstablishmentMeans(em);
        d.setLifeStage("egg");
        d.setSeason(Season.AUTUMN);
        d.setPathway("dark alley");
        d.setYear(1966);
        d.setDegreeOfEstablishment(DegreeOfEstablishment.ESTABLISHED);
        d.setRemarks("this isn't right");
        ds.add(TestEntityGenerator.setUserDate(d));
			}
		}
		return ds;
	}
}