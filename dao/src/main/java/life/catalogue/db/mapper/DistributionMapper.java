package life.catalogue.db.mapper;

import org.apache.ibatis.cursor.Cursor;
import life.catalogue.api.vocab.ThreatStatus;
import life.catalogue.api.model.Distribution;

import java.util.List;

import org.apache.ibatis.annotations.Param;

public interface DistributionMapper extends TaxonExtensionMapper<Distribution> {

  /**
   * Lists the ids of all taxa with more than one threat status for the same area, ignoring NOT_EVALUATED.
   */
  List<String> listTaxonIDsWithAmbiguousThreatStatus(@Param("datasetKey") int datasetKey);

  /**
   * Iterates the taxa of a dataset that have exactly one threat status in all their distributions, NOT_EVALUATED
   * ignored. Taxa with none or several are left out.
   */
  Cursor<TaxonThreatStatus> processThreatStatus(@Param("datasetKey") int datasetKey);

  class TaxonThreatStatus {
    private String taxonId;
    private ThreatStatus status;

    public String getTaxonId() {
      return taxonId;
    }

    public void setTaxonId(String taxonId) {
      this.taxonId = taxonId;
    }

    public ThreatStatus getStatus() {
      return status;
    }

    public void setStatus(ThreatStatus status) {
      this.status = status;
    }
  }
}
