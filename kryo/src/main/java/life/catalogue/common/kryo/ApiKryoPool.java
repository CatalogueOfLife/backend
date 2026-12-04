package life.catalogue.common.kryo;

import life.catalogue.api.model.*;
import life.catalogue.api.search.NameUsageWrapper;
import life.catalogue.api.search.SimpleDecision;
import life.catalogue.api.vocab.*;
import life.catalogue.api.vocab.area.*;
import life.catalogue.api.vocab.terms.*;
import life.catalogue.coldp.ColdpTerm;
import life.catalogue.common.date.FuzzyDate;
import life.catalogue.common.kryo.jdk.JdkImmutableListSerializer;
import life.catalogue.common.kryo.jdk.JdkImmutableMapSerializer;
import life.catalogue.common.kryo.jdk.JdkImmutableSetSerializer;

import org.gbif.dwc.terms.BibTexTerm;
import org.gbif.dwc.terms.TermFactory;
import org.gbif.dwc.terms.UnknownTerm;
import org.gbif.nameparser.api.*;

import java.net.URI;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

import com.esotericsoftware.kryo.Kryo;
import com.esotericsoftware.kryo.util.Pool;


/**
 * Creates a kryo factory usable for thread safe kryo pools that can deal with clb api classes.
 * We use Kryo for extremely fast byte serialization of temporary objects.
 * It is used to serialize various information in kvp stores during checklist indexing and nub builds.
 */
public class ApiKryoPool extends Pool<Kryo> {

  // no soft references: they cost a new SoftReference for every object freed to the pool, and under memory pressure
  // the garbage collector dropped pooled Kryos which then had to be created and configured again.
  // A pool never holds more Kryos than were in use at the same time.
  public ApiKryoPool() {
    super(true, false);
  }
  public ApiKryoPool(int maximumCapacity) {
    super(true, false, maximumCapacity);
  }

  @Override
  public Kryo create() {
    return configure(new Kryo());
  }

  public static Kryo configure(Kryo kryo) {
    kryo.setRegistrationRequired(true);

    // col core
    kryo.register(Agent.class);
    kryo.register(Authorship.class);
    kryo.register(BareName.class);
    kryo.register(Coordinate.class);
    kryo.register(Citation.class);
    kryo.register(Classification.class);
    kryo.register(Dataset.class);
    kryo.register(DatasetImport.class);
    kryo.register(DOI.class);
    kryo.register(Distribution.class);
    kryo.register(EditorialDecision.class);
    kryo.register(EditorialDecision.Mode.class);
    kryo.register(GenericArea.class);
    kryo.register(Identifier.class);
    kryo.register(Media.class);
    kryo.register(Name.class);
    kryo.register(ParsedNameUsage.class);
    kryo.register(NameRelation.class);
    kryo.register(Page.class);
    kryo.register(ParsedName.class);
    kryo.register(ParsedName.State.class);
    kryo.register(Reference.class);
    kryo.register(Sector.class);
    kryo.register(Sector.Mode.class);
    kryo.register(SimpleDecision.class);
    kryo.register(SimpleName.class);
    kryo.register(SpeciesEstimate.class);
    kryo.register(SpeciesInteraction.class);
    kryo.register(Synonym.class);
    kryo.register(Taxon.class);
    kryo.register(TaxGroup.class);
    kryo.register(TaxonConceptRelation.class);
    kryo.register(TaxonProperty.class);
    kryo.register(Treatment.class);
    kryo.register(TypeMaterial.class);
    kryo.register(TypifiedName.class);
    kryo.register(VerbatimRecord.class);
    kryo.register(VernacularName.class);

    // search
    kryo.register(NameUsageWrapper.class);
    kryo.register(SimpleDecision.class);
    kryo.register(SimpleVernacularName.class);

    // CSL classes & enums
    kryo.register(CslData.class);
    kryo.register(CslDate.class);
    kryo.register(CslName.class);
    kryo.register(CslName[].class);
    kryo.register(CSLType.class);
    kryo.register(int[][].class);
    kryo.register(String[].class);

    // date/time
    kryo.register(FuzzyDate.class, new FuzzyDateSerializer());
    kryo.register(LocalDate.class);
    kryo.register(LocalDateTime.class);

    // java & commons
    kryo.register(int[].class);
    kryo.register(URI.class, new URISerializer());
    kryo.register(UUID.class, new UUIDSerializer());
    registerCollectionClasses(kryo);

    // areas
    var areaSerde = new AreaSerializer();
    kryo.register(Area.class, areaSerde);

    // enums
    kryo.register(Country.class);
    kryo.register(DataFormat.class);
    kryo.register(DatasetOrigin.class);
    kryo.register(Setting.class);
    kryo.register(DatasetType.class);
    kryo.register(DistributionStatus.class);
    kryo.register(EnumMap.class);
    kryo.register(EnumSet.class);
    kryo.register(EstimateType.class);
    kryo.register(Frequency.class);
    kryo.register(Gender.class);
    kryo.register(Gazetteer.class);
    kryo.register(GeoTime.class);
    kryo.register(GeoTimeType.class);
    kryo.register(ImportState.class);
    kryo.register(Issue.class);
    kryo.register(JobStatus.class);
    kryo.register(License.class);
    kryo.register(Environment.class);
    kryo.register(MatchType.class);
    kryo.register(MediaType.class);
    kryo.register(NamePart.class);
    kryo.register(NameType.class);
    kryo.register(NomCode.class);
    kryo.register(NomRelType.class);
    kryo.register(NomStatus.class);
    kryo.register(Origin.class);
    kryo.register(Rank.class);
    kryo.register(Sex.class);
    kryo.register(SpeciesInteractionType.class);
    kryo.register(TaxonomicStatus.class);
    kryo.register(TaxonConceptRelType.class);
    kryo.register(TreatmentFormat.class);
    kryo.register(TypeStatus.class);
    kryo.register(InfoGroup.class);

    // term enums
    TermFactory.instance().registerTermEnum(BiboOntTerm.class);
    TermFactory.instance().registerTermEnum(ColdpTerm.class);
    TermFactory.instance().registerTermEnum(EolDocumentTerm.class);
    TermFactory.instance().registerTermEnum(EolReferenceTerm.class);
    TermFactory.instance().registerTermEnum(InatTerm.class);
    TermFactory.instance().registerTermEnum(TxtTreeTerm.class);
    TermFactory.instance().registerTermEnum(WfoTerm.class);
    for (Class cl : TermFactory.instance().listRegisteredTermEnums()) {
      kryo.register(cl);
    }
    kryo.register(UnknownTerm.class, new TermSerializer());
    kryo.register(BibTexTerm.class, new TermSerializer());

    // ADD NEW CLASS REGISTRATIONS HERE !!!
    // order of registration matters and changing the above list of registered classes
    // will change the persisted kryo class IDs.
    // If you do so all persisted data will be corrupted and needs to be rebuild !!!
    kryo.register(Dataset.UrlDescription.class);
    kryo.register(EntityType.class);
    kryo.register(SimpleNameLink.class);
    kryo.register(SimpleNameClassified.class);
    kryo.register(TaxGroup.class);
    kryo.register(EstablishmentMeans.class);
    kryo.register(DegreeOfEstablishment.class);
    kryo.register(Season.class);
    kryo.register(ThreatStatus.class);
    kryo.register(Sector.AuthorshipUpdate.class);
    kryo.register(SectorSettings.class);
    return kryo;
  }

  public static void registerCollectionClasses(Kryo kryo) {
    kryo.register(ArrayList.class);
    kryo.register(HashMap.class);
    kryo.register(HashSet.class);
    kryo.register(EnumMap.class);
    kryo.register(EnumSet.class);
    kryo.register(LinkedHashMap.class);
    kryo.register(LinkedList.class);
    kryo.register(Collections.emptyList().getClass());
    // private class, special registration
    try {
      Class clazz = Class.forName("java.util.Arrays$ArrayList");
      kryo.register(clazz);
    } catch (ClassNotFoundException e) {
      throw new RuntimeException(e);
    }
    // java9 immutable collections
    JdkImmutableListSerializer.registerSerializers(kryo);
    JdkImmutableMapSerializer.registerSerializers(kryo);
    JdkImmutableSetSerializer.registerSerializers(kryo);
    // fastutils
    FastUtilsSerializers.registerSerializers(kryo);
  }
}
