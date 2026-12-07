package life.catalogue.resources;

import life.catalogue.api.jackson.PermissiveEnumSerde;
import life.catalogue.api.model.EditorialDecision;
import life.catalogue.api.model.Sector;
import life.catalogue.api.model.TreeNode;
import life.catalogue.api.model.User;
import life.catalogue.api.search.NameUsageSearchParameter;
import life.catalogue.api.util.VocabularyUtils;
import life.catalogue.api.vocab.*;
import life.catalogue.api.vocab.area.*;
import life.catalogue.common.ws.MoreMediaTypes;
import life.catalogue.dw.jersey.filter.VaryAccept;
import life.catalogue.img.ImgConfig;
import life.catalogue.parser.AreaLabelLookup;
import life.catalogue.parser.AreaParser;
import life.catalogue.parser.UnparsableException;

import life.catalogue.release.IdProvider;
import org.gbif.dwc.terms.Term;
import org.gbif.dwc.terms.TermFactory;
import org.gbif.dwc.terms.UnknownTerm;
import org.gbif.nameparser.api.Rank;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import javax.annotation.Nullable;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.reflect.FieldUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.reflect.ClassPath;

import life.catalogue.api.model.CSLType;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;

@Path("/vocab")
@Produces(MediaType.APPLICATION_JSON)
public class VocabResource {
  
  private static final Logger LOG = LoggerFactory.getLogger(VocabResource.class);
  private static final Pattern GETTER_NAME = Pattern.compile("^(?:is|get|has)([A-Z])(.+)");
  private static final Map<Class<? extends Enum>, Set<String>> ignoreFields = Map.of(
    Rank.class, Set.of("speciesOrBelow", "genusOrSuprageneric", "infrageneric", "infragenericStrictly", "infrasubspecific", "cultivarRank")
  );
  private static final String NAME_PROP = "name";
  private static final String DESCRIPTION_PROP = "description";
  // other shapes of the areas of a gazetteer, each in a subdirectory of the gazetteer named like it
  private static final Set<String> GAZETTEER_VARIANTS = Set.of("eez");
  private final Map<String, Class<Enum>> vocabs;
  private final List<String> vocabNames;
  private final File gazetteerDir;
  private final AreaLabelLookup areaLabelLookup;

  public VocabResource(@Nullable File gazetteerDir, @Nullable AreaLabelLookup areaLabelLookup) {
    this.gazetteerDir = gazetteerDir;
    this.areaLabelLookup = areaLabelLookup;
    LOG.info("Scan for available vocabularies");
    Map<String, Class<Enum>> enums = Maps.newHashMap();
    try {
      scanVocabPackage(DatasetOrigin.class, enums);
      scanVocabPackage(Rank.class, enums);
      scanVocabPackage(Gazetteer.class, enums);

      // manually add scattered enums
      for (Class<?> clazz : List.of(
          User.Role.class,
          ImgConfig.Scale.class,
          EditorialDecision.Mode.class,
          Sector.Mode.class,
          NameUsageSearchParameter.class,
          CSLType.class,
          TreeNode.Type.class,
          Sector.AuthorshipUpdate.class)) {
        add(enums, clazz);
      }
      // manually hide enums which also exist as gazetteers
      remove(enums, Continent.class);

    } catch (IOException e) {
      LOG.error("Failed to init enum class map", e);
    }
    vocabs = Map.copyOf(enums);
    List<String> names = new ArrayList<>(enums.keySet());
    names.add("language");
    names.add("geotime");
    names.add("term");
    Collections.sort(names);
    vocabNames = List.copyOf(names);
  }

  private static void scanVocabPackage(Class cl, Map<String, Class<Enum>> enums) throws IOException {
    var p = cl.getPackage();
    LOG.debug("Scan package {} for enums", p);
    for (ClassPath.ClassInfo info : ClassPath.from(VocabResource.class.getClassLoader()).getTopLevelClasses(p.getName())) {
      add(enums, info.load());
    }
  }

  private static void add(Map<String, Class<Enum>> enums, Class<?> clazz) {
    if (clazz.isEnum()) {
      LOG.debug("Adding enum {} to vocabularies", clazz.getSimpleName());
      if (enums.put(binaryName(clazz), (Class<Enum>) clazz) != null) {
        LOG.warn("Enum {} has the same key {} as an already existing vocabulary", clazz.getName(), binaryName(clazz));
      }
    }
  }

  private static void remove(Map<String, Class<Enum>> enums, Class<?> clazz) {
    if (clazz.isEnum()) {
      LOG.debug("Removing enum {} from vocabularies", clazz.getSimpleName());
      enums.remove(binaryName(clazz));
    }
  }

  @GET
  public List<String> list() {
    return vocabNames;
  }
  
  @GET
  @Path("term")
  public <TE extends Enum & Term> List<Term> terms(@QueryParam("prefix") String prefix, @QueryParam("classOnly") boolean classOnly) {
    Set<Class<? extends Enum>> classes = new HashSet<>( TermFactory.instance().listRegisteredTermEnums() );
    if (prefix != null) {
      prefix = prefix.toLowerCase().trim();
      Iterator<Class<? extends Enum>> iter = classes.iterator();
      while (iter.hasNext()) {
        Class<TE> tec = (Class<TE>) iter.next();
        if (!prefix.equals( tec.getEnumConstants()[0].prefix())) {
          iter.remove();
        }
      }
    }
    
    List<Term> terms = new ArrayList<>();
    for (Class<? extends Enum> clazz : classes) {
      Class<TE> tec = (Class<TE>) clazz;
      for (TE te : tec.getEnumConstants()) {
        if (!classOnly || te.isClass()) {
          terms.add(te);
        }
      }
    }
    
    return terms;
  }

  @GET
  @Path("term/{prefix}:{name}")
  public Map<String, Object> term(@PathParam("prefix") String prefix, @PathParam("name") String name, @QueryParam("class") Boolean isClass) throws IllegalAccessException {
    String term = prefix + ":" + name;
    Term t = isClass == null ?
      TermFactory.instance().findTerm(term) :
      TermFactory.instance().findTerm(term, isClass);
    if (t instanceof UnknownTerm) {
      return null;
    }
    Map<String, Object> map = enumFields((Enum)t);
    map.put("prefixedName", t.prefixedName());
    map.put("qualifiedName", t.qualifiedName());
    map.remove("normQName");
    return map;
  }
  
  @GET
  @Path("language")
  public Map<String, String> languageTitles() {
    return Language.values().stream().collect(Collectors.toMap(Language::getCode, Language::getTitle));
  }
  
  @GET
  @Path("language/{code}")
  public String languageTitle(@PathParam("code") String code) {
    var lang = Language.byCode(code);
    return lang == null ? null : lang.getTitle();
  }
  
  @GET
  @Path("geotime")
  public Collection<GeoTime> geotimes(@QueryParam("type") GeoTimeType type) {
    if (type == null) {
      return GeoTime.TIMES.values();
    }
    // filter by scale
    List<GeoTime> times = new ArrayList<>();
    for (GeoTime gt : GeoTime.TIMES.values()) {
      if (type.equals(gt.getType())) {
        times.add(gt);
      }
    }
    Collections.sort(times);
    return times;
  }
  
  @GET
  @Path("geotime/{name}")
  public GeoTime geotime(@PathParam("name") String name) {
    return GeoTime.byName(name);
  }
  
  @GET
  @Path("geotime/{name}/children")
  public List<GeoTime> geotimeChildren(@PathParam("name") String name) {
    GeoTime time = GeoTime.byName(name);
    if (time == null) {
      throw new life.catalogue.api.exception.NotFoundException(GeoTime.class, name);
    }
    List<GeoTime> children = new ArrayList<>();
    for (GeoTime gt : GeoTime.TIMES.values()) {
      if (gt.getParent() != null && gt.getParent().equals(time)) {
        children.add(gt);
      }
    }
    Collections.sort(children);
    return children;
  }

  @GET
  @Path("area")
  public Collection<?> areas(@QueryParam("gazetteer") Gazetteer gazetteer) throws IllegalAccessException {
    if (gazetteer == null) {
      throw new IllegalArgumentException("gazetteer parameter required");
    }
    // we only support a few gazetteers now
    return switch (gazetteer) {
      case ISO -> isoAreas();
      default -> labels(gazetteer);
    };
  }

  /**
   * The countries as the full vocabulary, followed by the subdivisions and historic codes only known by their label.
   */
  private List<Object> isoAreas() throws IllegalAccessException {
    List<Object> areas = new ArrayList<>(enumList(Country.class));
    if (areaLabelLookup != null && areaLabelLookup.hasLabels(Gazetteer.ISO)) {
      labels(Gazetteer.ISO).stream()
          .filter(a -> Country.fromIsoCode(a.getId()).isEmpty())
          .forEach(areas::add);
    }
    return areas;
  }

  private List<GenericArea> labels(Gazetteer gazetteer) throws NotFoundException {
    if (areaLabelLookup != null && areaLabelLookup.hasLabels(gazetteer)) {
      return areaLabelLookup.listLabels(gazetteer).entrySet().stream()
          .map(e -> new GenericArea(gazetteer, e.getKey(), e.getValue()))
          .sorted(Comparator.comparing(GenericArea::getId))
          .collect(Collectors.toList());
    }
    throw new NotFoundException(gazetteer + " enumeration not available");
  }

  @GET
  @VaryAccept
  @Path("area/{scheme}:{id}")
  public Optional<?> area(@PathParam("scheme") String scheme, @PathParam("id") String id) {
    try {
      return AreaParser.PARSER.parse(scheme, id)
        .filter(this::notUnknown)
        .map(a -> a instanceof Enum ? enumFields((Enum) a) : a);
    } catch (UnparsableException e) {
      throw new NotFoundException(e.getMessage());
    }
  }

  private boolean notUnknown(Area area) {
    return area instanceof Enum || areaLabelLookup == null || !areaLabelLookup.isUnknown(area.getGazetteer(), area.getId());
  }

  /**
   * Returns the GeoJSON Feature for an area id within a gazetteer.
   * Backed by static files served from the configured gazetteer directory; 404 if the directory is
   * unconfigured or no file exists for that id.
   * @param scheme the gazetteer scheme
   * @param id the area id, case sensitive!
   * @param variant an optional other shape of the same area, so far only {@code eez} for iso countries with their
   *                exclusive economic zone. An area without that variant, like every iso subdivision or any area of
   *                a gazetteer without variants, gets its default shape, so clients can always ask for it.
   */
  @GET
  @VaryAccept
  @Path("area/{scheme}:{id}")
  @Produces({MoreMediaTypes.APP_GEOJSON})
  public Response areaGeojson(@PathParam("scheme") String scheme, @PathParam("id") String id,
                              @QueryParam("variant") String variant) {
    if (StringUtils.isBlank(id)) {
      throw new NotFoundException();
    }
    String vdir = variantDir(variant);
    java.nio.file.Path gazetteer = gazetteerPath(scheme);
    if (vdir != null) {
      java.nio.file.Path feature = featurePath(gazetteer.resolve(vdir), id);
      if (Files.isRegularFile(feature)) {
        return fileResponse(feature, MoreMediaTypes.APP_GEOJSON);
      }
    }
    return fileResponse(featurePath(gazetteer, id), MoreMediaTypes.APP_GEOJSON);
  }

  /**
   * The feature file of an id in the features folder of the given gazetteer or variant directory.
   * Ids that would resolve outside of it are a 404.
   */
  private static java.nio.file.Path featurePath(java.nio.file.Path dir, String id) {
    java.nio.file.Path base = dir.resolve("features");
    java.nio.file.Path feature = base.resolve(normalizeFilename(id) + ".geojson").toAbsolutePath().normalize();
    if (!feature.startsWith(base)) {
      throw new NotFoundException();
    }
    return feature;
  }

  /**
   * A simplified map of a whole gazetteer, 404 for gazetteers without shapes.
   * @param name the gazetteer, case insensitive
   * @param variant an optional variant of the map, so far only {@code eez} for iso. 404 if the gazetteer has none.
   */
  @GET
  // the suffixes of this and the next two are stripped by SuffixAcceptRequestFilter before matching
  @Path("gazetteer/{name}/overview")
  @Produces(MoreMediaTypes.APP_GEOJSON)
  public Response gazetteerOverview(@PathParam("name") String name, @QueryParam("variant") String variant) {
    return fileResponse(variantPath(name, variant).resolve("overview.geojson"), MoreMediaTypes.APP_GEOJSON);
  }

  /**
   * How and when the files of a gazetteer were built, with the number of its entries and shapes.
   * @param name the gazetteer, case insensitive
   */
  @GET
  @Path("gazetteer/{name}/build")
  public Response gazetteerBuild(@PathParam("name") String name) {
    return fileResponse(gazetteerPath(name).resolve("build.json"), MediaType.APPLICATION_JSON);
  }

  /**
   * All entries of a gazetteer as id and label, as a file as it is compact and some have hundreds of thousands.
   * @param name the gazetteer, case insensitive
   */
  @GET
  @Path("gazetteer/{name}/labels")
  @Produces(MoreMediaTypes.TEXT_TSV)
  public Response gazetteerLabels(@PathParam("name") String name) {
    return fileResponse(gazetteerPath(name).resolve("labels.tsv"), MoreMediaTypes.TEXT_TSV);
  }

  /**
   * A drawn world map of a gazetteer with an id on each of its areas, 404 for the many gazetteers without one.
   * @param name the gazetteer, case insensitive
   * @param variant an optional variant of the map, so far only {@code eez} for iso. 404 if the gazetteer has none.
   */
  @GET
  @Path("gazetteer/{name}/map.svg")
  @Produces(MoreMediaTypes.IMG_SVG)
  public Response gazetteerMap(@PathParam("name") String name, @QueryParam("variant") String variant) {
    return fileResponse(variantPath(name, variant).resolve("map.svg"), MoreMediaTypes.IMG_SVG);
  }

  /**
   * A small preview image of the map of a gazetteer, 404 for gazetteers without a map.
   * @param name the gazetteer, case insensitive
   * @param variant an optional variant of the map, so far only {@code eez} for iso. 404 if the gazetteer has none.
   */
  @GET
  // the .png suffix is stripped by SuffixAcceptRequestFilter before matching, unlike the .svg of map.svg
  @Path("gazetteer/{name}/map-thumb")
  @Produces(MoreMediaTypes.IMG_PNG)
  public Response gazetteerMapThumb(@PathParam("name") String name, @QueryParam("variant") String variant) {
    return fileResponse(variantPath(name, variant).resolve("map-thumb.png"), MoreMediaTypes.IMG_PNG);
  }

  /**
   * The directory of a gazetteer, or of one of its variants if one is given.
   */
  private java.nio.file.Path variantPath(String name, @Nullable String variant) {
    String vdir = variantDir(variant);
    java.nio.file.Path dir = gazetteerPath(name);
    return vdir == null ? dir : dir.resolve(vdir);
  }

  /**
   * The subdirectory of a gazetteer holding the files of a variant, null for no variant.
   * @throws IllegalArgumentException for an unknown variant, a 400
   */
  @Nullable
  private static String variantDir(@Nullable String variant) {
    if (StringUtils.isBlank(variant)) {
      return null;
    }
    String v = variant.strip().toLowerCase();
    if (!GAZETTEER_VARIANTS.contains(v)) {
      throw new IllegalArgumentException("Unknown gazetteer variant " + variant + ", only " + GAZETTEER_VARIANTS + " exist");
    }
    return v;
  }

  /**
   * The directory of a gazetteer in the configured gazetteer directory.
   * Only known gazetteers resolve, so that a request can't point anywhere else.
   */
  private java.nio.file.Path gazetteerPath(String name) {
    if (gazetteerDir == null || StringUtils.isBlank(name)) {
      throw new NotFoundException();
    }
    try {
      return gazetteerDir.toPath().resolve(Gazetteer.of(name).prefix()).toAbsolutePath().normalize();
    } catch (IllegalArgumentException e) {
      throw new NotFoundException();
    }
  }

  private static Response fileResponse(java.nio.file.Path file, String mediaType) {
    if (!Files.isRegularFile(file)) {
      throw new NotFoundException();
    }
    StreamingOutput out = output -> Files.copy(file, output);
    return Response.ok(out, mediaType).build();
  }

  /**
   * Mirrors the col-gazetteers build-script id normalization (scripts/common/ids.py):
   * collapse runs of whitespace, colons, slashes and backslashes into a single dash,
   * collapse repeated dashes, and strip leading/trailing dashes. Case is preserved —
   * some upstream gazetteers (e.g. IHO S-23 sub-basin codes like {@code 28A} vs
   * {@code 28a}) treat case as a meaningful distinction.
   */
  @VisibleForTesting
  static String normalizeFilename(String s) {
    if (s == null) return null;
    String norm = BAD_CHARS.matcher(s.strip()).replaceAll("-");
    norm = REPEAT_DASH.matcher(norm).replaceAll("-");
    int start = 0;
    int end = norm.length();
    while (start < end && norm.charAt(start) == '-') start++;
    while (end > start && norm.charAt(end - 1) == '-') end--;
    return norm.substring(start, end);
  }

  private static final Pattern BAD_CHARS = Pattern.compile("[\\s:/\\\\]+");
  private static final Pattern REPEAT_DASH = Pattern.compile("-{2,}");


  /**
   * The svg icon of a TaxGroup, built from public domain PhyloPic silhouettes.
   * @param name the TaxGroup name, case insensitive
   */
  @GET
  @Path("taxgroup/{name}/icon.svg")
  @Produces(MoreMediaTypes.IMG_SVG)
  public Response taxGroupIcon(@PathParam("name") String name) {
    return taxGroupIcon(name, null, MoreMediaTypes.IMG_SVG);
  }

  /**
   * The png icon of a TaxGroup in one of the sizes of {@link TaxGroup.SIZE}.
   * @param name the TaxGroup name, case insensitive
   * @param px width and height in pixels
   */
  @GET
  // the .png suffix is stripped by SuffixAcceptRequestFilter before matching, turning it into Accept: image/png
  @Path("taxgroup/{name}/icon/{px}")
  @Produces(MoreMediaTypes.IMG_PNG)
  public Response taxGroupIconPng(@PathParam("name") String name, @PathParam("px") int px) {
    var size = TaxGroup.size(px);
    if (size == null) {
      throw new NotFoundException();
    }
    return taxGroupIcon(name, size, MoreMediaTypes.IMG_PNG);
  }

  private static Response taxGroupIcon(String name, @Nullable TaxGroup.SIZE size, String mediaType) {
    var icon = VocabularyUtils.lookup(name, TaxGroup.class)
      .map(g -> g.iconResource(size))
      .orElseThrow(NotFoundException::new);
    StreamingOutput out = output -> {
      try (var in = icon.openStream()) {
        in.transferTo(output);
      }
    };
    return Response.ok(out, mediaType).build();
  }

  @GET
  @Path("{vocab}")
  @Produces({MediaType.APPLICATION_JSON, MoreMediaTypes.TEXT_TSV, MediaType.TEXT_PLAIN})
  public List<Map<String, Object>> values(@PathParam("vocab") String vocab) throws IllegalAccessException {
    if (vocab != null && vocabs.containsKey(vocab.toLowerCase())) {
      return enumList(vocabs.get(vocab.toLowerCase()));
    }
    throw new NotFoundException();
  }

  @GET
  @Path("{vocab}/{name}")
  public Optional<Map<String, Object>> value(@PathParam("vocab") String vocab, @PathParam("name") String name) {
    if (vocabs.containsKey(vocab.toLowerCase())) {
      return VocabularyUtils.lookup(name, vocabs.get(vocab.toLowerCase()))
        .map(VocabResource::enumFields);
    }
    throw new NotFoundException();
  }

  @GET
  @Path("country/{code}")
  public Optional<Map<String, Object>> country(@PathParam("code") String code) {
    return Country.fromIsoCode(code)
      .map(VocabResource::enumFields);
  }

  private static Map<String, Object> enumFields(Enum<?> entry) {
    Map<String, Object> map = new TreeMap<>();
    try {
      for (var m : entry.getDeclaringClass().getDeclaredMethods()) {
        var matcher = GETTER_NAME.matcher(m.getName());
        if (Modifier.isPublic(m.getModifiers()) && !m.isSynthetic() && m.getParameterCount()==0 && matcher.find()) {
          final String name = matcher.group(1).toLowerCase() + matcher.group(2);
          Object val = m.invoke(entry);
          if (val != null) {
            if (val instanceof Class) {
              Class<?> cl = (Class<?>) val;
              val = cl.getSimpleName();
            }
          }
          map.put(name, val);
        }
      }

      for (Field f : entry.getDeclaringClass().getDeclaredFields()) {
        if (!f.isEnumConstant() && !Modifier.isStatic(f.getModifiers()) && !f.getName().equals("$VALUES")) {
          Object val = FieldUtils.readField(f, entry, true);
          if (val != null) {
            if (val instanceof Class) {
              Class<?> cl = (Class<?>) val;
              val = cl.getSimpleName();
            }
          }
          map.put(f.getName(), val);
        }
      }

      if (ignoreFields.containsKey(entry.getClass())) {
        ignoreFields.get(entry.getClass()).forEach(map::remove);
      }
      // enums documented in javadoc only, like those of name-parser-api
      if (map.get(DESCRIPTION_PROP) == null) {
        String doc = EnumJavadoc.descriptions(entry.getDeclaringClass()).get(entry.name());
        if (doc != null) {
          map.put(DESCRIPTION_PROP, doc);
        }
      }
    } catch (IllegalAccessException | InvocationTargetException e) {
      throw new RuntimeException(e);
    }
    if (!map.containsKey(NAME_PROP)) {
      map.put(NAME_PROP, PermissiveEnumSerde.enumValueName(entry));
    }
    return map;
  }

  @VisibleForTesting
  public static List<Map<String, Object>> enumList(Class<? extends Enum> clazz) throws IllegalAccessException {
    List<Map<String, Object>> values = new ArrayList<>();
    for (Enum entry : clazz.getEnumConstants()) {
      Map<String, Object> map = enumFields(entry);
      values.add(map);
    }
    return values;
  }
  
  private static String binaryName(Class clazz) {
    if (clazz.isMemberClass()) {
      return StringUtils.substringAfterLast(clazz.getName(),".").toLowerCase();
      
    } else {
      return clazz.getSimpleName().toLowerCase();
    }
  }
}
