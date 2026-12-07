package life.catalogue.importer.dwca;

import life.catalogue.api.model.*;
import life.catalogue.api.vocab.*;
import life.catalogue.api.vocab.area.Gazetteer;
import life.catalogue.api.vocab.terms.InatTerm;
import life.catalogue.api.vocab.terms.WfoTerm;
import life.catalogue.coldp.ColdpTerm;
import life.catalogue.csv.MappingInfos;
import life.catalogue.dao.ReferenceFactory;
import life.catalogue.importer.InterpreterBase;
import life.catalogue.importer.store.ImportStore;
import life.catalogue.importer.store.model.NameUsageData;
import life.catalogue.importer.store.model.RelationData;
import life.catalogue.interpreter.NameInterpreter;
import life.catalogue.parser.*;

import org.gbif.dwc.terms.*;
import org.gbif.nameparser.api.NomCode;
import org.gbif.nameparser.api.Rank;

import java.util.*;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.Lists;

import javax.annotation.Nullable;

/**
 * Interprets a verbatim record and transforms it into a name, taxon and unique references.
 */
public class DwcInterpreter extends InterpreterBase {
  private static final Logger LOG = LoggerFactory.getLogger(DwcInterpreter.class);
  private static final Map<Term, Identifier.Scope> ALT_ID_TERMS = new HashMap<>();
  static {
    ALT_ID_TERMS.put(DwcTerm.taxonConceptID, null);
    ALT_ID_TERMS.put(WfoTerm.wfoID, Identifier.Scope.WFO);
    ALT_ID_TERMS.put(WfoTerm.tplID, Identifier.Scope.TPL);
    ALT_ID_TERMS.put(WfoTerm.ipniID, Identifier.Scope.IPNI);
  }
  private static final Set<String> IS_TRUE = Set.of("isinvasive", "invasive", "ishybrid", "hybrid");
  // WoRMS uses its custom Invasiveness term instead of dwc:degreeOfEstablishment, https://github.com/CatalogueOfLife/backend/issues/1511
  // type statuses of the GBIF types and specimen extension that designate a type name, not a specimen
  private static final Pattern TYPE_NAME_STATUS = Pattern.compile("^type[ _-]?(species|genus|subgenus|family|tribe)$", Pattern.CASE_INSENSITIVE);
  private static final Term WORMS_INVASIVENESS = UnknownTerm.build("http://www.marinespecies.org/traits/Invasiveness", "Invasiveness", false);

  private final Term idTerm;
  private final Map<String, String> dwcaID2taxonID = new HashMap<>();

  public DwcInterpreter(DatasetSettings settings, MappingInfos mappingFlags, ReferenceFactory refFactory, ImportStore store) {
    super(settings, refFactory, store, false);
    idTerm = mappingFlags.hasTaxonId() ? DwcTerm.taxonID : DwcaTerm.ID;
  }

  public Optional<NameUsageData> interpretUsage(VerbatimRecord v) {
    // name
    return interpretName(v).map(pnu -> {
      var nu = interpretUsage(idTerm, pnu, DwcTerm.taxonomicStatus, TaxonomicStatus.ACCEPTED, v, DwcTerm.originalNameUsageID, DwcTerm.acceptedNameUsageID, ALT_ID_TERMS);
      if (idTerm == DwcTerm.taxonID) {
        // remember dwca ids for extension lookups
        var dwcaID = v.getRaw(DwcaTerm.ID);
        // for bare names u.ID is null !
        if (nu.ud.getId() != null && !nu.ud.getId().equals(dwcaID)) {
          dwcaID2taxonID.put(dwcaID, nu.ud.getId());
        }
      }
      if (nu.ud.isNameUsageBase()) {
        var nub = nu.ud.asNameUsageBase();
        // we interpret parent/accepted/original relations in 2nd iteration in inserts...
        nub.setLink(uri(v, Issue.URL_INVALID, DcTerm.references));
        // explicit accordingTo & namePhrase - the authorship could already have set these properties!
        if (v.hasTerm(DwcTerm.nameAccordingTo)) {
          setAccordingTo(nu.ud.usage, v.get(DwcTerm.nameAccordingTo), v);
        }
      }
      nu.ud.usage.setRemarks(v.get(DwcTerm.taxonRemarks));
      return nu;
    });
  }

  public static class TaxonAndProperties extends Taxon {
    public final Map<Term, String> properties = new HashMap<>();
    public boolean isEmpty() {
      return properties.isEmpty() &&
        getEnvironments().isEmpty() &&
        isExtinct() == null &&
        getTemporalRangeStart() == null;
    }
  }

  public List<TaxonAndProperties> interpretSpeciesProfile(VerbatimRecord v) {
    var tp = new TaxonAndProperties();
    String refID;
    if (v.hasTerm(DcTerm.source)) {
      var ref = buildReference(v.get(DcTerm.source), v);
      if (ref != null) {
        refID = ref.getId();
        tp.getReferenceIds().add(refID);
      }
    }

    super.setReference(v, ColdpTerm.referenceID, tp.getReferenceIds()::add);

    if (v.hasTerm(GbifTerm.isExtinct)) {
      tp.setExtinct(bool(v, GbifTerm.isExtinct));
    }
    addEnv(v, GbifTerm.isFreshwater, Environment.FRESHWATER, tp);
    addEnv(v, GbifTerm.isMarine, Environment.MARINE, tp);
    addEnv(v, GbifTerm.isTerrestrial, Environment.TERRESTRIAL, tp);

    if (v.hasTerm(GbifTerm.livingPeriod)) {
      tp.setTemporalRangeStart(v.get(GbifTerm.livingPeriod));
    }
    // all other flags as properties
    addProperty(v, GbifTerm.isInvasive, tp.properties, this::normBoolean);
    addProperty(v, GbifTerm.isHybrid, tp.properties, this::normBoolean);
    addProperty(v, GbifTerm.ageInDays, tp.properties);
    addProperty(v, GbifTerm.sizeInMillimeters, tp.properties);
    addProperty(v, GbifTerm.massInGrams, tp.properties);
    addProperty(v, GbifTerm.lifeForm, tp.properties);
    addProperty(v, DwcTerm.habitat, tp.properties);
    addProperty(v, DwcTerm.sex, tp.properties);

    if (!tp.isEmpty()) {
      return List.of(tp);
    }
    return Collections.emptyList();
  }

  private void addProperty(VerbatimRecord v, Term term, Map<Term, String> properties) {
    addProperty(v, term, properties, null);
  }

  private void addProperty(VerbatimRecord v, Term term, Map<Term, String> properties, @Nullable Function<String, String> valueTransformer) {
    if (v.hasTerm(term)) {
      String value = valueTransformer == null ? v.get(term) : valueTransformer.apply(v.get(term));
      properties.put(term, value);
    }
  }

  private String normBoolean(String value) {
    if (value == null || value.isEmpty()) {
      return null;
    }
    var bool = SafeParser.parse(BooleanParser.PARSER, value).orNull();
    if (bool != null) {
      return bool.toString();
    }
    return IS_TRUE.contains(value.toLowerCase().trim()) ? "true" : value;
  }

  public List<Taxon> interpretAltIdentifiers(VerbatimRecord v) {
    if (v.hasTerm(DcTerm.identifier)) {
      Taxon t = new Taxon();
      t.setIdentifier(new ArrayList<>());
      t.getIdentifier().add(Identifier.parse(v.getRaw(DcTerm.identifier)));
      return List.of(t);
    }
    return Collections.emptyList();
  }

  private void addEnv(VerbatimRecord v, GbifTerm term, Environment env, TaxonAndProperties tp) {
    if (v.hasTerm(term)) {
      if (bool(v, Issue.ENVIRONMENT_INVALID, false, term)) {
        tp.getEnvironments().add(env);
      }
    }
  }

  /**
   * Return the taxonID for the given record by preferring explicit taxonID values over dwca.ID values that make use of the
   * lookup from core records.
   */
  String taxonID(VerbatimRecord v) {
    if (v.hasTerm(DwcTerm.taxonID)) {
      return v.getRaw(DwcTerm.taxonID);
    }
    String dwcaID = v.getRaw(DwcaTerm.ID);
    if (dwcaID2taxonID.containsKey(dwcaID)) {
      return dwcaID2taxonID.get(dwcaID);
    }
    return dwcaID;
  }

  Optional<RelationData<NomRelType>> interpretNameRelation(VerbatimRecord rec) {
    var opt = interpretRelations(rec, ColdpTerm.type, NomRelTypeParser.PARSER, DwcaTerm.ID, ColdpTerm.relatedNameID, ColdpTerm.relatedTaxonScientificName, ColdpTerm.remarks, ColdpTerm.referenceID);
    if (opt.isPresent()) {
      var rel = opt.get();
      // name relation records have the dwca id as FROM - convert to the taxonID of the core
      if (dwcaID2taxonID.containsKey(rel.getFromID())) {
        rel.setFromID(dwcaID2taxonID.get(rel.getFromID()));
      }
      if (rec.hasTerm(DcTerm.bibliographicCitation)) {
        Reference ref = refFactory.fromDWC(rec.get(ColdpTerm.referenceID), rec.get(DcTerm.bibliographicCitation), null, rec);
        rel.setReferenceId(ref.getId());
      }
      return opt;
    }
    return Optional.empty();
  }
  
  List<Reference> interpretReference(VerbatimRecord rec) {
    var r = Lists.newArrayList(refFactory.fromDC(rec.getRaw(DcTerm.identifier),
        rec.get(DcTerm.bibliographicCitation),
        rec.get(DcTerm.creator),
        rec.get(DcTerm.date),
        rec.get(DcTerm.title),
        rec.get(DcTerm.source),
        rec
    ));
    return r;
  }

  /**
   * As used by Plazi
   */
  List<Reference> interpretEolReference(VerbatimRecord v) {
    return Lists.newArrayList(refFactory.fromEOL(v));
  }
  
  List<Distribution> interpretDistribution(VerbatimRecord rec) {
    // WoRMS uses its custom Invasiveness term instead of dwc:degreeOfEstablishment, https://github.com/CatalogueOfLife/backend/issues/1511
    final Term tDegree = rec.hasTerm(DwcTerm.degreeOfEstablishment) ? DwcTerm.degreeOfEstablishment : WORMS_INVASIVENESS;
    // try to figure out an area
    if (rec.hasTerm(DwcTerm.locationID)) {
      final String locationID = rec.getRaw(DwcTerm.locationID);
      final String locality = rec.get(DwcTerm.locality);
      // A locationID that is no gazetteer id, e.g. ALBANIA in GRIIS, only yields a free text area.
      // Use the countryCode instead when there is one, flagging the locationID as invalid.
      // See https://github.com/CatalogueOfLife/rcol/issues/9
      if (rec.hasTerm(DwcTerm.countryCode)) {
        var area = interpretArea(null, locationID, locality, IssueContainer.VOID);
        if (area.isPresent() && area.get().getGazetteer() == Gazetteer.TEXT) {
          rec.add(Issue.DISTRIBUTION_AREA_INVALID);
          return createDwcDistribution(Gazetteer.ISO, rec.get(DwcTerm.countryCode), rec.get(DwcTerm.country), rec, tDegree);
        }
      }
      return createDwcDistribution(null, locationID, locality, rec, tDegree);

    } else if (rec.hasTerm(DwcTerm.countryCode) && !rec.hasTerm(DwcTerm.locality)) {
      return createDwcDistribution(Gazetteer.ISO, rec.get(DwcTerm.countryCode), rec.get(DwcTerm.country), rec, tDegree);

    } else if (rec.hasTerm(DwcTerm.locality) || rec.hasTerm(DwcTerm.country)) {
      return createDwcDistribution(Gazetteer.TEXT, null, rec.getFirst(DwcTerm.locality, DwcTerm.country), rec, tDegree);

    } else {
      rec.add(Issue.DISTRIBUTION_INVALID);
      return Collections.emptyList();
    }
  }

  private List<Distribution> createDwcDistribution(@Nullable Gazetteer gazetteer, String locationID, String location,
                                                   VerbatimRecord rec, Term tDegree) {
    return createDistribution(gazetteer, locationID, location, rec,
        DwcTerm.occurrenceStatus,
        DwcTerm.establishmentMeans,
        tDegree,
        DwcTerm.pathway,
        IucnTerm.threatStatus,
        DwcTerm.eventDate,
        null,
        DwcTerm.lifeStage,
        DwcTerm.occurrenceRemarks,
        this::setReference);
  }
  
  List<VernacularName> interpretVernacularName(VerbatimRecord rec) {
    var vns = super.interpretVernacular(rec,
        this::setReference,
        DwcTerm.vernacularName,
        null,
        GbifTerm.isPreferredName,
        DcTerm.language,
        DwcTerm.sex,
        DwcTerm.taxonRemarks,
        DwcTerm.locality,
        DwcTerm.countryCode, DwcTerm.country
    );
    for (var vn : vns) {
      // try with iNat lexicon - a specific iNat hack
      if ((vn.getLanguage() == null || vn.getLanguage().equalsIgnoreCase("und")) && rec.hasTerm(InatTerm.lexicon)) {
        vn.setLanguage(SafeParser.parse(LanguageParser.PARSER, rec.get(InatTerm.lexicon)).orNull());
      }
      // iNat also shares dc:contributor which we add to remarks
      if (rec.hasTerm(DcElement.contributor) || rec.hasTerm(DcTerm.contributor)) {
        vn.addRemarks("Contributed by " + rec.getFirst(DcElement.contributor, DcTerm.contributor));
      }
    }
    return vns;
  }

  List<Media> interpretGbifMedia(VerbatimRecord rec) {
    return interpretMedia(rec, this::setReference,
        DcTerm.type,
        DcTerm.identifier,
        DcTerm.references,
        DcTerm.license,
        DcTerm.creator,
        DcTerm.created,
        DcTerm.title,
        DcTerm.format,
        DcTerm.description
    );
  }

  List<Media> interpretAcMedia(VerbatimRecord rec) {
    return interpretMedia(rec, this::setReference,
      Set.of(DcTerm.type, DcElement.type),
      Set.of(AcTerm.accessURI),
      Set.of(AcTerm.furtherInformationURL, DcTerm.references),
      Set.of(DcTerm.license, DcTerm.rights),
      Set.of(DcTerm.creator, DcElement.creator),
      Set.of(XmpTerm.CreateDate, DcTerm.created),
      Set.of(DcTerm.title, DcElement.title),
      Set.of(DcTerm.format),
      Set.of(AcTerm.comments, AcTerm.reviewerComments)
    );
  }

  List<TaxonProperty> interpretMeasurements(VerbatimRecord rec) {
    return super.interpretProperty(rec,
      this::setReference,
      DwcTerm.measurementType,
      DwcTerm.measurementValue,
      null,
      null,
      DwcTerm.measurementRemarks
    );
  }

  List<TaxonProperty> interpretDescriptions(VerbatimRecord rec) {
    return super.interpretProperty(rec,
      this::setReference,
      DcTerm.type,
      DcTerm.description,
      null,
      null,
      DcTerm.license
    );
  }

  /**
   * Reads the dc:source citation string and looks up or creates a new reference.
   * Sets the reference id of the referenced object.
   * @param obj
   * @param v
   */
  /**
   * Sets the reference given as dc:source, or as dc:bibliographicCitation which the GBIF types and specimen extension
   * uses for the publication of a type designation.
   */
  private void setReference(Referenced obj, VerbatimRecord v) {
    if (v.hasTerm(DcTerm.source) || v.hasTerm(DcTerm.bibliographicCitation)) {
      Reference ref = refFactory.fromCitation(null, v.getFirst(DcTerm.bibliographicCitation, DcTerm.source), v);
      if (ref != null) {
        if (ref.getVerbatimKey() == null) {
          // create new reference with verbatim key, we've never seen this before!
          ref.setVerbatimKey(v.getId());
          store.references().create(ref);
        }
        obj.setReferenceId(ref.getId());
      }
    }
  }

  /**
   * The name of a DwC record as the import interprets it, without the published in reference which needs the store.
   * Also used by the interpreter corpus tools, so they see exactly what an import sees.
   */
  public static Optional<ParsedNameUsage> interpretName(NameInterpreter nameInterpreter, String id, VerbatimRecord v) {
    return nameInterpreter.interpret(id, v.getFirst(DwcTerm.taxonRank, DwcTerm.verbatimTaxonRank), Rank.UNRANKED,
      v.get(DwcTerm.scientificName),v.get(DwcTerm.scientificNameAuthorship), v.get(DwcTerm.namePublishedInYear),
      null, v.getFirst(DwcTerm.genericName, DwcTerm.genus), v.getFirst(DwcTerm.infragenericEpithet),
      v.get(DwcTerm.specificEpithet), v.get(DwcTerm.infraspecificEpithet), v.get(DwcTerm.cultivarEpithet),
      null, null,null, null,null, null,
      null, null, DwcTerm.nomenclaturalCode, DwcTerm.nomenclaturalStatus, ColdpTerm.nameType,
      DcTerm.references, null, DwcTerm.scientificNameID, v
    );
  }

  @Override
  public Optional<ParsedNameUsage> reinterpretName(String id, VerbatimRecord v, NomCode code) {
    return interpretName(nameInterpreter(code), id, v);
  }

  private Optional<ParsedNameUsage> interpretName(VerbatimRecord v) {
    Optional<ParsedNameUsage> opt = interpretName(nameInterpreter, taxonID(v), v);

    // publishedIn
    if (opt.isPresent()) {
      Name n = opt.get().getName();
      if (v.hasTerm(DwcTerm.namePublishedInID) || v.hasTerm(DwcTerm.namePublishedIn)) {
        Reference ref = refFactory.fromDWC(v.getRaw(DwcTerm.namePublishedInID), v.get(DwcTerm.namePublishedIn), v.get(DwcTerm.namePublishedInYear), v);
        if (ref != null) {
          if (ref.getVerbatimKey() == null) {
            // create new reference with verbatim key, we've never seen this before!
            ref.setVerbatimKey(v.getId());
            store.references().create(ref);
          }
          n.setPublishedInId(ref.getId());
          n.setPublishedInPage(ref.getPage());
        }
      }
    }
    return opt;
  }

  /**
   * True if a record of the GBIF types and specimen extension designates a type name, e.g. the type species of a genus,
   * rather than a type specimen. A record without a type status is taken to give a type name if it has a scientific name.
   */
  boolean isTypeName(VerbatimRecord rec) {
    if (rec.hasTerm(DwcTerm.typeStatus)) {
      return TYPE_NAME_STATUS.matcher(rec.get(DwcTerm.typeStatus).trim()).matches();
    }
    return rec.hasTerm(DwcTerm.scientificName);
  }

  /**
   * Converts a type name record of the GBIF types and specimen extension into a TYPE name relation
   * from the name of the core taxon to its type name.
   * The type name is looked up by its scientific name, authorship and rank among the names of the dataset,
   * the related id remains empty unless there is exactly one such name.
   */
  Optional<RelationData<NomRelType>> interpretTypeName(VerbatimRecord rec) {
    if (!rec.hasTerm(DwcTerm.scientificName)) {
      return Optional.empty();
    }
    var rel = new RelationData<NomRelType>(NomRelType.TYPE, taxonID(rec), null);
    rel.setRelatedScientificName(rec.get(DwcTerm.scientificName));
    rel.setRemarks(typeDesignation(rec));
    setReference(rel, rec);
    interpretName(nameInterpreter, taxonID(rec), rec).ifPresent(pnu -> {
      Name n = pnu.getName();
      Rank rank = n.getRank() == null || n.getRank().isUncomparable() ? null : n.getRank();
      var ids = store.nameIDsByName(n.getScientificName(), n.getAuthorship(), rank, true);
      if (ids.size() == 1) {
        rel.setToID(ids.iterator().next());
      }
    });
    return Optional.of(rel);
  }

  private static String typeDesignation(VerbatimRecord rec) {
    var sb = new StringJoiner("; ");
    if (rec.hasTerm(GbifTerm.typeDesignationType)) {
      sb.add(rec.get(GbifTerm.typeDesignationType) + " designation");
    }
    if (rec.hasTerm(GbifTerm.typeDesignatedBy)) {
      sb.add("designated by " + rec.get(GbifTerm.typeDesignatedBy));
    }
    return sb.length() == 0 ? null : sb.toString();
  }

  /**
   * Converts occurrences or GBIF types and specimen records with a type status to TypeMaterial instances
   */
  Optional<TypeMaterial> interpretTypeMaterial(VerbatimRecord rec) {
    if (rec.hasTerm(DwcTerm.typeStatus)) {
      Optional<? extends TypeStatus> status;
      try {
        status = TypeStatusParser.PARSER.parse(rec.get(DwcTerm.typeStatus));
      } catch (UnparsableException e) {
        rec.add(Issue.TYPE_STATUS_INVALID);
        status = Optional.of(TypeStatus.OTHER);
      }

      if (status.isPresent()) {
        TypeMaterial m = new TypeMaterial();
        m.setId(rec.getRaw(DwcTerm.occurrenceID));
        m.addName(taxonID(rec), status.get()); // needs to point to a Name.ID !!!
        m.setCitation(rec.get(DwcTerm.verbatimLabel));
        m.setLocality(rec.get(DwcTerm.locality));
        m.setCountry(SafeParser.parse(CountryParser.PARSER, rec.get(DwcTerm.country)).orNull(Issue.COUNTRY_INVALID, rec));
        try {
          CoordParser.PARSER.parse(rec.getFirst(DwcTerm.decimalLatitude, DwcTerm.verbatimLatitude),
            rec.getFirst(DwcTerm.decimalLongitude, DwcTerm.verbatimLongitude)
          ).ifPresent(m::setCoordinate);
        } catch (UnparsableException e) {
          rec.add(Issue.LAT_LON_INVALID);
        }
        m.setAltitude(rec.getFirst(DwcTerm.minimumElevationInMeters, DwcTerm.maximumElevationInMeters));
        m.setSex(SafeParser.parse(SexParser.PARSER, rec.get(DwcTerm.sex)).orNull(Issue.TYPE_MATERIAL_SEX_INVALID, rec));
        m.setInstitutionCode(rec.get(DwcTerm.institutionCode));
        m.setCatalogNumber(rec.get(DwcTerm.catalogNumber));
        m.setAssociatedSequences(rec.get(DwcTerm.associatedSequences));
        m.setHost(null);
        m.setDate(rec.getFirst(DwcTerm.eventDate, DwcTerm.verbatimEventDate));
        m.setCollector(rec.get(DwcTerm.recordedBy));
        m.setLink(uri(rec, Issue.URL_INVALID, DcTerm.references));
        // pool other infos in remarks
        m.addRemarks(rec.get(DwcTerm.individualCount));
        m.addRemarks(rec.get(DwcTerm.sex));
        m.addRemarks(typeDesignation(rec));
        setReference(m, rec);
        return Optional.of(m);
      }
    }
    return Optional.empty();
  }

  public Optional<Treatment> interpretTreatment(VerbatimRecord v) {
    if (v.hasTerm(DcTerm.description)) {
      Treatment t = new Treatment();
      t.setId(v.getFirstRaw(DwcTerm.taxonID, DwcaTerm.ID));
      t.setFormat(TreatmentFormat.HTML);
      t.setDocument(v.getRaw(DcTerm.description));
      return Optional.of(t);
    }
    return Optional.empty();
  }
}
