package life.catalogue.interpreter;

import life.catalogue.api.model.*;
import life.catalogue.api.util.ObjectUtils;
import life.catalogue.api.vocab.Issue;
import life.catalogue.api.vocab.NomStatus;
import life.catalogue.api.vocab.Origin;
import life.catalogue.api.vocab.Setting;
import life.catalogue.common.tax.AuthorAtoms;
import life.catalogue.parser.*;
import life.catalogue.parser.NameParser;

import org.gbif.dwc.terms.Term;
import org.gbif.nameparser.api.*;
import org.gbif.nameparser.util.RankUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import javax.annotation.Nullable;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;

import static life.catalogue.parser.SafeParser.parse;
import static org.apache.commons.lang3.StringUtils.trimToNull;

/**
 * Generic interpreter for name instances dealing with parsing and atomic inputs.
 * Expected to be used by all import interpreters as well as other inputs for names, e.g. matching.
 */
public class NameInterpreter {

  private static final Logger LOG = LoggerFactory.getLogger(NameInterpreter.class);
  private static final Pattern EPITHET_RANK_MARKER = Pattern.compile("^((?:var|f|subsp)[. ])");
  private static final Pattern WHITESPACE = Pattern.compile("\\s+");

  protected final DatasetSettings settings;
  private final boolean preferAtoms;
  private final boolean dontInferRanks;

  /**
   * Used settings for interpreting a name:
   * Setting.EPITHET_ADD_HYPHEN
   * Setting.NOMENCLATURAL_CODE
   * Setting.DONT_INFER_RANKS
   */
  public NameInterpreter(DatasetSettings settings, boolean preferAtomsDefault) {
    this.settings = settings;
    preferAtoms = settings.getBoolDefault(Setting.PREFER_NAME_ATOMS, preferAtomsDefault);
    dontInferRanks = settings.isEnabled(Setting.DONT_INFER_RANKS);
  }

  /**
   * @return a copy of this interpreter that interprets names without a code of their own with the given one,
   *         e.g. a code decided from the classification of an import
   */
  public NameInterpreter withCode(NomCode code) {
    var copy = new DatasetSettings(settings);
    copy.put(Setting.NOMENCLATURAL_CODE, code);
    return new NameInterpreter(copy, preferAtoms);
  }

  public Optional<ParsedNameUsage> interpret(SimpleName sn, IssueContainer issues) {
    if (sn == null) {
      issues.add(Issue.NOT_INTERPRETED);
      return Optional.empty();
    }
    return interpret(false,
      sn.getId(), sn.getCode(), sn.getRank(), sn.getName(), sn.getAuthorship(), null,
      null, null, null, null, null, null,
      null, null, null,null,null,null,
      null,null, null, null,
      null, null, null, issues
    );
  }

  public Optional<ParsedNameUsage> interpret(final String id, String vrank, @Nullable Rank defaultRank,
                                             final String sciname, final String authorship, final String publishedInYear,
                                             final String uninomial, final String genus, final String infraGenus, final String species, String infraspecies, final String cultivar,
                                             @Nullable Term combAuthors, @Nullable Term combExAuthors, @Nullable Term combAuthorsYear, @Nullable Term basAuthors, @Nullable Term basExAuthors, @Nullable Term basAuthorsYear,
                                             @Nullable Term notho, @Nullable Term originalSpelling, @Nullable Term nomCode, @Nullable Term nomStatus,
                                             @Nullable Term nameType, @Nullable Term link, @Nullable Term remarks, @Nullable Term identifiers, VerbatimRecord v) {
    // parse rank & code as they improve name parsing
    final NomCode code = SafeParser.parse(NomCodeParser.PARSER, v.get(nomCode)).orNull(Issue.NOMENCLATURAL_CODE_INVALID, v);

    // sometimes a rank marker is given as part of the epithet
    if (vrank == null && infraspecies != null) {
      var m = EPITHET_RANK_MARKER.matcher(infraspecies);
      if (m.find()) {
        vrank = m.group(1).trim();
        infraspecies = m.replaceFirst("").trim();
      }
    }
    Rank rank = ObjectUtils.coalesce(defaultRank, Rank.UNRANKED);
    // we only parse ranks given with more than one char. c or g alone can be very ambiguous, see https://github.com/CatalogueOfLife/data/issues/302
    if (vrank != null && (vrank.length()>1 || vrank.equals("f") || vrank.equals("v"))) {
      try {
        // use advanced rank parser that takes the code into account!
        var parsedRank = RankParser.PARSER.parse(code, vrank);
        if (parsedRank.isPresent()) {
          rank = parsedRank.get();
        }
      } catch (UnparsableException e) {
        v.add(Issue.RANK_INVALID);
        rank = Rank.OTHER;
      }
    } else if (vrank != null) {
      v.add(Issue.RANK_INVALID);
      rank = Rank.OTHER;
    }

    // other enums
    NamePart nothoVal = parse(NamePartParser.PARSER, v.get(notho)).orNull(Issue.NOTHO_INVALID, v);
    Boolean originalSpellingVal = parse(BooleanParser.PARSER, v.get(originalSpelling)).orNull(Issue.ORIGINAL_SPELLING_INVALID, v);
    // the name type a source declares, e.g. OTHER for an informal label like "Large mammal" that must not be parsed
    NameType declaredType = parse(NameTypeParser.PARSER, v.get(nameType)).orNull(Issue.NAME_TYPE_INVALID, v);

    // a given unranked, no rank or clade says the source has no rank, not that the name has none,
    // so it allows to infer a rank just as no rank at all
    final boolean allowToInferRank = vrank == null || rank == Rank.UNRANKED;

    // now the real thing
    var opt = interpret(allowToInferRank,
      id, code, rank, sciname, authorship, publishedInYear,
      uninomial, genus, infraGenus, species, infraspecies, cultivar,
      v.get(combAuthors), v.get(combExAuthors), v.get(combAuthorsYear), v.get(basAuthors), v.get(basExAuthors), v.get(basAuthorsYear),
      nothoVal, originalSpellingVal, v.get(nomStatus), declaredType,
      v.getRaw(link), InterpreterUtils.replaceHtml(v.get(remarks),true), v.getRaw(identifiers), v
    );
    // keep the verbatim id
    opt.ifPresent(parsedNameUsage -> parsedNameUsage.getName().setVerbatimKey(v.getId()));
    return opt;
  }

  /**
   * Whether the parser derived the rank from an explicit rank marker in the name string
   * (e.g. "subsp.", "var.", "f.", "subg.", "sect.") as opposed to the name structure alone.
   * A bi- or trinomial without any marker yields SPECIES or the vague INFRASPECIFIC_NAME, and a uninomial
   * yields UNRANKED or a suffix based suprageneric rank - none of which is a statement by the user.
   * An infrageneric epithet in brackets after the genus with no species epithet following is a marker too:
   * Chaetoceros (Hyalochaete) can only be a name below the genus, so it keeps the vague INFRAGENERIC_NAME, which
   * leaves subgenus and section open but rules out the plant genus Hyalochaete that shares its canonical name.
   * An indetermined name, flagged by the parser, states its rank by the marker standing in for the missing epithet:
   * Xysticus sp. or Chaetoceros (Hyalochaete) spp. are species, never the genus whose canonical name they share.
   * The parser only gives a species aggregate for a marker like agg., coll. or group, so that rank is always stated.
   */
  private static boolean hasExplicitRankMarker(Name n, IssueContainer issues) {
    Rank r = n.getRank();
    if (r != null && r.notOtherOrUnranked() && issues.contains(Issue.INDETERMINED)) {
      return true;
    }
    if (r == Rank.SPECIES_AGGREGATE) {
      return true;
    }
    if (r == Rank.INFRAGENERIC_NAME) {
      return n.getGenus() != null && n.getInfragenericEpithet() != null && n.getSpecificEpithet() == null;
    }
    return r != null && r.notOtherOrUnranked() && !r.isUncomparable()
           && (r.isInfraspecific() || r.isInfragenericStrictly());
  }

  private Optional<ParsedNameUsage> interpret(final boolean allowToInferRank,
                                              final String id, NomCode code, Rank rank, final String sciname, final String authorship, final String publishedInYear,
                                              final String uninomial, final String genus, final String infraGenus, final String species, String infraspecies, final String cultivar,
                                              final String combAuthors, final String combExAuthors, final String combAuthorsYear, final String basAuthors, final String basExAuthors, final String basAuthorsYear, 
                                              NamePart notho, Boolean originalSpelling, String nomStatus, @Nullable NameType declaredType,
                                              String link, String remarks, String identifiers, IssueContainer issues) {
      // default code & rank
      code = ObjectUtils.coalesce(code, settings.getEnum(Setting.NOMENCLATURAL_CODE));
      rank = ObjectUtils.coalesce(rank, Rank.UNRANKED);

      // author atoms (separate comb/bas columns) take precedence over any authorship string
      final boolean useAuthorAtoms = ObjectUtils.anyNonBlank(combAuthors, combExAuthors, combAuthorsYear, basAuthors, basExAuthors, basAuthorsYear);

      // a name the source declares to be of a non parsable type is taken as given, without parsing and without atoms
      final boolean unparsed = declaredType != null && !declaredType.isParsable() && StringUtils.isNotBlank(sciname);

      // this can be wrong in some cases, e.g. in DwC records often scientificName and just a genus is given
      final boolean useAtoms;
      if (unparsed) {
        useAtoms = false;
      } else if (preferAtoms || StringUtils.isBlank(sciname)) {
        if (rank.isInfragenericStrictly()) {
          // require uninomial or infragenus
          useAtoms = ObjectUtils.anyNonBlank(uninomial, infraGenus);
        } else if (rank.isSupraspecific()) {
          // require uninomial or genus
          useAtoms = ObjectUtils.anyNonBlank(uninomial, genus);
        } else if (rank.isInfraspecific()) {
          // require genus, species and one lower level epithet
          useAtoms = ObjectUtils.allNonBlank(genus, species) && ObjectUtils.anyNonBlank(infraspecies, cultivar);
        } else if (rank.isSpeciesOrBelow()) {
          // require genus and species
          useAtoms = ObjectUtils.allNonBlank(genus, species);
        } else {
          useAtoms = ObjectUtils.anyNonBlank(uninomial, genus, infraGenus, species, infraspecies);
        }
      } else {
        useAtoms = false;
      }

      // we can get the scientific name in various ways.
      // we prefer already atomized names as we want to trust humans more than machines.
      // Both ways parse a name string together with the authorship, unless author atoms are given,
      // which always take precedence over an authorship string
      final String authorshipToParse = useAuthorAtoms ? null : authorship;
      ParsedNameUsage pnu;
      if (useAtoms) {
        // issues about the atoms only apply if they are used in the end
        final IssueContainer atomIssues = IssueContainer.simple();
        ParsedNameUsage atomPNU = new ParsedNameUsage();
        Name atom = new Name();
        atom.setRank(rank);
        atom.setCode(code);
        atom.setNotho(notho);
        atom.setOriginalSpelling(originalSpelling);
        setDefaultNameType(atom);
        atomPNU.setName(atom);

        set(atomPNU, atom::setCultivarEpithet, cultivar, NamePart.INFRASPECIFIC);
        set(atomPNU, atom::setInfraspecificEpithet, sanitizeEpithet(infraspecies, atomIssues), NamePart.INFRASPECIFIC);
        set(atomPNU, atom::setSpecificEpithet, sanitizeEpithet(species, atomIssues), NamePart.SPECIFIC);
        set(atomPNU, atom::setInfragenericEpithet, infraGenus, NamePart.INFRAGENERIC);
        set(atomPNU, atom::setGenus, genus, NamePart.GENERIC);
        set(atomPNU, atom::setUninomial, uninomial, NamePart.GENERIC);

        // misplaced uninomial in genus field
        if (!atom.isBinomial() && rank.isGenusOrSuprageneric() && atom.getGenus() != null && atom.getInfragenericEpithet() == null) {
          if (atom.getUninomial() == null) {
            atom.setUninomial(atom.getGenus());
            atomIssues.add(Issue.UNINOMIAL_FIELD_MISPLACED);
          } else if (!atom.getUninomial().equals(atom.getGenus())) {
            atomIssues.add(Issue.INCONSISTENT_NAME);
          }
          atom.setGenus(null); // ignore genus if
        }
        // misplaced infrageneric in uninomial field
        if (rank.isInfragenericStrictly() && atom.getUninomial() != null) {
          if (atom.getInfragenericEpithet() == null) {
            atom.setInfragenericEpithet(atom.getUninomial()); // swap
            atomIssues.add(Issue.INFRAGENERIC_FIELD_MISPLACED);
          } else if (!atom.getUninomial().equals(atom.getInfragenericEpithet())) {
            atomIssues.add(Issue.INCONSISTENT_NAME);
          }
          atom.setUninomial(null); // no uninomial for infragenerics
        }
        atom.rebuildScientificName();

        // parse the name rebuilt from the atoms with the authorship to detect name type and potential problems,
        // and to parse the authorship together with the name, as for a scientific name
        Optional<ParsedNameUsage> parsed = NameParser.PARSER.parse(atom.getLabel(), authorshipToParse, rank, code, atomIssues);
        if (parsed.isEmpty()) {
          // only really happens for blank strings
          LOG.info("No name given for {}", id);
          return Optional.empty();
        }
        pnu = parsed.get();
        final Name pn = pnu.getName();
        // the atoms only ever claim the default type (SCIENTIFIC, or OTHER for viruses).
        // Whenever the parser classifies the reconstructed label as something else - unparsable,
        // but also an INFORMAL name like "Scoloplos sp. 1" whose epithet is an indetermination
        // marker - the parser wins and the atoms must not be used.
        // See https://github.com/CatalogueOfLife/data/issues/1568
        // The label is rebuilt from sanitised atoms, e.g. with lowercased epithets, so the verbatim scientific name
        // is parsed instead whenever there is one: "Hibiscus sp. Carnarvon (S.van Leeuwen 5110)" given with
        // the specificEpithet "sp. Carnarvon (S.van Leeuwen 5110)" or the hybrid formula "Acacia adsurgens x Acacia rhodophloia"
        // given with the specificEpithet "adsurgens x rhodophloia".
        // See https://github.com/CatalogueOfLife/backend/issues/1628
        if (!pn.getType().isParsable() || pn.getType() != atom.getType()) {
          if (StringUtils.isNotBlank(sciname)) {
            LOG.info("Atomized name {} appears to be of type {}. Use scientific name {}", atom.getLabel(), pn.getType(), sciname);
            pnu = NameParser.PARSER.parse(sciname, authorshipToParse, rank, code, issues).get();
          } else {
            LOG.info("Atomized name {} appears to be of type {}. Use the parsed atoms", atom.getLabel(), pn.getType());
            issues.add(atomIssues);
          }

        } else {
          issues.add(atomIssues);
          if (pnu.isDoubtful()) { // we might found brackets in the parsed genus
            atom.setGenus(pn.getGenus());
          }
          // if parsed compare with original atoms
          if (pn.isParsed() && (
              !Objects.equals(atom.getUninomial(), pn.getUninomial()) ||
              !Objects.equals(atom.getGenus(), pn.getGenus()) ||
              !Objects.equals(atom.getInfragenericEpithet(), pn.getInfragenericEpithet()) ||
              !Objects.equals(atom.getSpecificEpithet(), pn.getSpecificEpithet()) ||
              !Objects.equals(atom.getInfraspecificEpithet(), pn.getInfraspecificEpithet())
          )) {
            LOG.warn("Parsed and given name atoms differ: [{}] vs [{}]", pn.getLabel(), atom.getLabel());
            issues.add(Issue.PARSED_NAME_DIFFERS);
          }
          // the atoms win over the parsed name, the parse gave us the authorship, notes and flags
          pn.setUninomial(atom.getUninomial());
          pn.setGenus(atom.getGenus());
          pn.setInfragenericEpithet(atom.getInfragenericEpithet());
          pn.setSpecificEpithet(atom.getSpecificEpithet());
          pn.setInfraspecificEpithet(atom.getInfraspecificEpithet());
          pn.setCultivarEpithet(atom.getCultivarEpithet());
          pn.setRank(atom.getRank());
          if (!atom.getNotho().isEmpty()) {
            pn.setNotho(atom.getNotho());
          }
          // whatever the parser could not make sense of in the label is no part of the atoms
          pn.setUnparsed(null);
          pn.rebuildScientificName();
        }
        if (atomPNU.isExtinct()) {
          pnu.setExtinct(true);
        }

      } else if (StringUtils.isNotBlank(sciname)) {
        // be careful, this infers ranks from the name - unless the declared type keeps it from being parsed
        pnu = NameParser.PARSER.parse(sciname, authorshipToParse, rank, code, unparsed ? declaredType : null, issues).get();

      } else {
        LOG.info("No name given for {}", id);
        return Optional.empty();
      }

      // assign best rank
      // we potentially have an explicit one and one coming from the name parser that does inferal based on rank markers and suffices
      // we dont want to infer uninomials by their name endings - it works in most cases, but the few errors we get are really bad
      // see https://github.com/CatalogueOfLife/data/issues/438
      if (allowToInferRank && !dontInferRanks && rank.otherOrUnranked()) {
        // we can infer the rank a little but be careful
        Rank inferred;
        if (pnu.getName().getRank() != null && pnu.getName().getRank().notOtherOrUnranked()) {
          // might be inferred already by the parser
          inferred = pnu.getName().getRank();
        } else {
          inferred = RankUtils.inferRank(pnu.getName());
        }
        // we ignore inferred ranks for uninomials above genera as these are suffix based
        // infrageneric names for plants mostly contain explicit rank markers, so we keep those
        // Also require the name to be a proper scientific name starting uppercase (not a placeholder
        // like NCBI "cellular organisms" whose lowercase-starting two-word form fools the parser into SPECIES)
        if (!inferred.isGenusOrSuprageneric() && (
          (
            pnu.getName().getType() == NameType.SCIENTIFIC && (StringUtils.isBlank(sciname) || !Character.isLowerCase(sciname.charAt(0)))
          ) || (
            pnu.getName().getType() == NameType.INFORMAL && issues.contains(Issue.INDETERMINED)
          )
        )){
          rank = inferred;
        }
      } else if (rank.otherOrUnranked() && hasExplicitRankMarker(pnu.getName(), issues)) {
        // A rank marker written into the name string is the user stating the rank, not an inference from the
        // name structure - so honour it even when inference is off. Without this the marker only atomizes the
        // name and its rank is dropped, leaving e.g. a match request for "Festuca rubra subsp. pruinosa"
        // unable to tell the subspecies from the variety of the same epithet.
        // See https://github.com/CatalogueOfLife/backend/issues/1577
        rank = pnu.getName().getRank();
      }
      // finally use it
      pnu.getName().setRank(rank);


      // +++ AUTHORSHIP +++
      // do we have a parsed authorship given? That always takes precedence.
      // Otherwise the authorship string was parsed together with the name above
      if (useAuthorAtoms) {
        pnu.getName().setCombinationAuthorship(buildAuthorship(combAuthors, combExAuthors, combAuthorsYear));
        pnu.getName().setBasionymAuthorship(buildAuthorship(basAuthors, basExAuthors, basAuthorsYear));
        pnu.getName().rebuildAuthorship();
      }

      // populate name published in through various channels and verify its a real nomenclatural date
      if (publishedInYear != null){
        Integer year = InterpreterUtils.parseNomenYear(publishedInYear, issues);
        if (year != null) {
          pnu.getName().setPublishedInYear(year);
        }
      }
      if (pnu.getName().getCombinationAuthorship() != null && pnu.getName().getCombinationAuthorship().getYear() != null){
        final String authorYear = pnu.getName().getCombinationAuthorship().getYear();
        Integer year = InterpreterUtils.parseNomenYear(authorYear, issues);
        if (year != null) {
          final Integer pubYear = pnu.getName().getPublishedInYear();
          if (pubYear == null) {
            pnu.getName().setPublishedInYear(year);
          } else if (!pubYear.equals(year)
              // a year range like 1880-1887 includes any year in it
              && !InterpreterUtils.inYearRange(year, publishedInYear)
              && !InterpreterUtils.inYearRange(pubYear, authorYear)
          ) {
            issues.add(Issue.PUBLISHED_YEAR_CONFLICT);
          }
        }
      }

      // common basics
      pnu.getName().setId(id);
      pnu.getName().setOrigin(Origin.SOURCE);
      pnu.getName().setLink(parse(UriParser.PARSER, link).orNull());
      pnu.getName().setRemarks(remarks);

      // the notho term names a single part only, so it adds to the hybrid markers found in the name
      if (notho != null) {
        addNotho(pnu.getName(), notho);
      }
      ObjectUtils.setIfNotNull(pnu.getName()::setOriginalSpelling, originalSpelling);
      // applies default dataset code if we cannot find or parse any
      // Always make sure this happens BEFORE we update the canonical scientific name
      ObjectUtils.setIfNotNull(pnu.getName()::setCode, code);
      // a code neither the record nor the dataset gave is the parser's guess, if any
      pnu.setCodeGiven(code != null);
      if (code == null && pnu.getName().getCode() != null) {
        issues.add(Issue.NOMENCLATURAL_CODE_INFERRED);
      }

      // name status can be explicitly given or as part of the nom notes from the authorship
      // dont store the explicit name status, it only remains as verbatim and interpreted data
      // see https://github.com/CatalogueOfLife/backend/issues/760
      NomStatus status           = parse(NomStatusParser.PARSER, nomStatus).orNull(Issue.NOMENCLATURAL_STATUS_INVALID, issues);
      NomStatus statusAuthorship = parse(NomStatusParser.PARSER, pnu.getName().getNomenclaturalNote()).orNull(Issue.NOMENCLATURAL_STATUS_INVALID, issues);
      if (statusAuthorship != null) {
        issues.add(Issue.AUTHORSHIP_CONTAINS_NOMENCLATURAL_NOTE);
      }
      // both given? do they match up?
      if (status != null && statusAuthorship != null) {
        if (status != statusAuthorship && !status.isCompatible(statusAuthorship)) {
          issues.add(Issue.CONFLICTING_NOMENCLATURAL_STATUS);
        }
      }
      // the parser flags a manuscript name itself, which is the weakest source
      pnu.getName().setNomStatus(ObjectUtils.coalesce(status, statusAuthorship, pnu.getName().getNomStatus()));
      deriveMisspellingFromRemarks(pnu.getName(), remarks, issues);
      if (nomStatus != null && (pnu.getName().getNomStatus() == null || !nomStatus.trim().equalsIgnoreCase(pnu.getName().getNomStatus().name()))) {
        // add raw status to remarks
        pnu.getName().addRemarks(nomStatus);
      }
      pnu.getName().setIdentifier(InterpreterUtils.interpretIdentifiers(identifiers, null, issues));

      // finally update the scientificName with the canonical form if we can
      pnu.getName().rebuildScientificName();

      // look for irregularities and flag issues
      if (pnu.getName().hasParsedAuthorship()) {
        verifyNomenYear(pnu.getName().getCombinationAuthorship(), issues);
        verifyNomenYear(pnu.getName().getBasionymAuthorship(), issues);
      }

      return Optional.of(pnu);
  }

  /**
   * Many sources squeeze a nomenclatural statement into their single taxonomic status column,
   * e.g. dwc:taxonomicStatus=nomen nudum, junior homonym or nomen rejiciendum.
   * The taxstatus.csv row for such a value declares the NomStatus it implies (see EnumNote), and
   * this applies it if the name has none yet - neither from an explicit column nor from a
   * nomenclatural note in the authorship.
   * <p>
   * It is the weakest of the 3 sources, so it only ever applies when the other two came up empty
   * and therefore never conflicts with them.
   *
   * @param n the name, already through interpret() so any explicit nomStatus is resolved
   * @param fromTaxonomicStatus the status the taxonomic status value implies, usually null
   */
  /**
   * Sources like WoRMS state a misspelling only in the remarks of a name, e.g. "misspelling - incorrect subsequent spelling".
   * If the entire remarks are such a statement, the name gets the status ORTHOGRAPHIC_VARIANT,
   * unless it already has a status that contradicts it. A status compatible with it, i.e. NOT_ESTABLISHED, is refined.
   * Remarks that only mention a misspelling among other text are left alone.
   * See https://github.com/CatalogueOfLife/backend/issues/1662
   */
  @VisibleForTesting
  static void deriveMisspellingFromRemarks(Name n, @Nullable String remarks, IssueContainer issues) {
    if (remarks == null || n.getNomStatus() == NomStatus.ORTHOGRAPHIC_VARIANT) return;
    if (NomStatusParser.PARSER.parseOrNull(remarks) == NomStatus.ORTHOGRAPHIC_VARIANT
        && (n.getNomStatus() == null || n.getNomStatus().isCompatible(NomStatus.ORTHOGRAPHIC_VARIANT))
    ) {
      n.setNomStatus(NomStatus.ORTHOGRAPHIC_VARIANT);
      issues.add(Issue.DERIVED_NOMENCLATURAL_STATUS);
    }
  }

  public static void deriveNomStatus(Name n, @Nullable NomStatus fromTaxonomicStatus, IssueContainer issues) {
    if (n == null || fromTaxonomicStatus == null || n.getNomStatus() != null) return;
    n.setNomStatus(fromTaxonomicStatus);
    issues.add(Issue.DERIVED_NOMENCLATURAL_STATUS);
  }

  private static Authorship buildAuthorship(String author, String ex, String year) {
    Authorship a = new Authorship();
    AuthorAtoms.decode(parseAuthors(author), a);
    a.setExAuthors(parseAuthors(ex));
    AuthorAtoms.decodeYear(year, a);
    return a;
  }

  /**
   * @return the authors of a pipe separated list, an empty list for none as the parser has it, never null
   */
  private static List<String> parseAuthors(String author) {
    if (author != null){
      return Arrays.stream(StringUtils.split(author, '|'))
                   .map(NameInterpreter::cleanAuthor)
                   .filter(Objects::nonNull)
                   .collect(Collectors.toList());
    }
    return new ArrayList<>();
  }

  private static String cleanAuthor(String author) {
    if (author != null){
      return StringUtils.trimToNull(StringUtils.normalizeSpace(author));
    }
    return null;
  }

  private static void verifyNomenYear(Authorship authorship, IssueContainer issues) {
    InterpreterUtils.parseNomenYear(authorship.getYear(), issues);
  }

  /**
   * sets a name part while parsing out and setting any potential extinct daggers or hybrid markers.
   */
  private static void set(ParsedNameUsage pnu, Consumer<String> setter, String epithet, NamePart part) {
    var epi = new ExtinctName(epithet);
    setter.accept(epi.name);
    if (epi.extinct) {
      pnu.setExtinct(true);
    }
    // a nothospecies of a nothogenus carries markers on both parts
    if (epi.hybrid) {
      addNotho(pnu.getName(), part);
    }
  }

  private static void addNotho(Name n, NamePart part) {
    var notho = EnumSet.of(part);
    notho.addAll(n.getNotho());
    n.setNotho(notho);
  }


  protected boolean requireTerm(VerbatimRecord v, Term term, Issue notExistingIssue){
    if (!v.hasTerm(term)) {
      v.add(notExistingIssue);
      return false;
    }
    return true;
  }

  /**
   * Lowercases an epithet only if it is a single word, or made one by EPITHET_ADD_HYPHEN.
   * Several words are rather a phrase like "sp. Carnarvon (S.van Leeuwen 5110)" whose proper nouns keep their case,
   * see https://github.com/CatalogueOfLife/backend/issues/1628
   */
  private String sanitizeEpithet(String epithet, IssueContainer issues) {
    epithet = trimToNull(epithet);
    if (epithet == null) {
      return null;
    }
    if (settings.isEnabled(Setting.EPITHET_ADD_HYPHEN) && WHITESPACE.matcher(epithet).find()) {
      epithet = WHITESPACE.matcher(epithet).replaceAll("-");
      issues.add(Issue.MULTI_WORD_EPITHET);
    }
    if (!epithet.equals(epithet.toLowerCase())) {
      issues.add(Issue.UPPERCASE_EPITHET);
      if (!WHITESPACE.matcher(epithet).find()) {
        epithet = epithet.toLowerCase();
      }
    }
    return epithet;
  }

  private static void setDefaultNameType(Name n) {
    if (n.getCode() == NomCode.VIRUS) {
      // name-parser v4.2 dropped NameType.VIRUS; viruses are OTHER, the virus signal lives on NomCode.VIRUS
      n.setType(NameType.OTHER);
    } else {
      n.setType(NameType.SCIENTIFIC);
    }
  }
}
