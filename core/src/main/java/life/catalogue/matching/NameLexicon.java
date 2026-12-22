package life.catalogue.matching;

import life.catalogue.matching.mmap.MmapIO;

import java.io.*;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.IntPredicate;

import javax.annotation.Nullable;

/**
 * The canonical names of a matcher store as names index keys, to find the name a misspelt one was meant to be.
 * A key is the folded, stemmed, lower case canonical name the names index uses, see NameIndexImpl.key, so
 * a hit is a canonical names index id of the store and the variants the index already unifies are no typos here.
 *
 * <p>Exactly one word of the name may differ, its first letter must agree and the edits allowed depend on its
 * length. An epithet of an accepted name of the dataset is a real word and never taken for a typo: Virgularia
 * glacialis is no misspelt Virgularia gracilis while an accepted Ptilosarcus glacialis exists. Synonyms keep
 * misspellings and orthographic variants, so theirs are not: Rosa orietalis does not protect Streptopelia orietalis.
 * A uninomial is never taken for one that only differs in a suprageneric rank ending, Diapriinae is no Diapriidae.
 * Bi- and trinomials first look for another epithet within their genus, then for another genus with the same epithets.
 *
 * <p>One flat little endian layout serves a heap array and a memory mapped file alike:
 * <pre>
 * header   magic, version, nWords, nNames, nDeletes, nEpithets, long blobLen, 16 reserved bytes
 * int[nWords+1]  word offsets into the blob, the distinct first words sorted
 * int[nWords+1]  name runs of each word
 * int[nNames]    canonical ids of the names, sorted by word and rest
 * int[nNames+1]  offsets of the rest of each name (its words after the first) into the blob
 * long[nDeletes] 39 bit hashes of each word and its deletions of one letter after the first, with the word index
 *                in the low 24 bits, sorted (a symmetric delete index). 39 bits keep the packed value positive
 * long[nEpithets] sorted 64 bit hashes of every epithet word of an accepted name
 * byte[blobLen]  the ASCII words and rests
 * </pre>
 * See docs/2026-12-21-gbif-match-parity.md
 */
public final class NameLexicon {
  static final int MAGIC = 0x434C465A; // CLFZ
  static final int VERSION = 1;
  static final int HEADER = 48;
  private static final int WORD_BITS = 24;
  private static final long WORD_MASK = (1L << WORD_BITS) - 1;
  // standard suprageneric rank endings of the codes, longest first. Two names differing in them are two ranks
  private static final String[] RANK_ENDINGS = {
    "oideae", "iformes", "aceae", "oidea", "ineae", "idae", "inae", "ales", "eae", "ini", "ina", "ida"
  };

  /**
   * A canonical name of the lexicon and the edits it is away from the query.
   */
  public record Hit(int canonicalId, int distance) {}

  private final MemorySegment seg;
  private final int nWords;
  private final int nNames;
  private final int nDeletes;
  private final int nEpithets;
  private final long wordOff;
  private final long runOff;
  private final long nameIds;
  private final long restOff;
  private final long deletes;
  private final long epithets;
  private final long blob;

  private NameLexicon(MemorySegment seg) throws IOException {
    this.seg = seg;
    if (seg.byteSize() < HEADER || seg.get(MmapIO.INT, 0) != MAGIC) {
      throw new IOException("No name lexicon");
    }
    if (seg.get(MmapIO.INT, 4) != VERSION) {
      throw new IOException("Name lexicon of another version " + seg.get(MmapIO.INT, 4));
    }
    nWords = seg.get(MmapIO.INT, 8);
    nNames = seg.get(MmapIO.INT, 12);
    nDeletes = seg.get(MmapIO.INT, 16);
    nEpithets = seg.get(MmapIO.INT, 20);
    long blobLen = seg.get(MmapIO.LONG, 24);
    if (nWords < 0 || nNames < 0 || nDeletes < 0 || nEpithets < 0 || blobLen < 0) {
      throw new IOException("Corrupt name lexicon header");
    }
    wordOff = HEADER;
    runOff = wordOff + 4L * (nWords + 1);
    nameIds = runOff + 4L * (nWords + 1);
    restOff = nameIds + 4L * nNames;
    deletes = restOff + 4L * (nNames + 1);
    epithets = deletes + 8L * nDeletes;
    blob = epithets + 8L * nEpithets;
    if (blob + blobLen != seg.byteSize()) {
      throw new IOException("Name lexicon of " + seg.byteSize() + " bytes, its header describes " + (blob + blobLen));
    }
  }

  /**
   * @param seg a lexicon written by {@link #write(Iterable, File)}, usually memory mapped
   * @throws IOException if it holds no lexicon of this version
   */
  public static NameLexicon open(MemorySegment seg) throws IOException {
    return new NameLexicon(seg);
  }

  /**
   * Builds a lexicon on the heap in which every name is accepted.
   * @param keys canonical names index ids with their names index key
   */
  public static NameLexicon heap(Iterable<Map.Entry<Integer, String>> keys) {
    return heap(keys, id -> true);
  }

  /**
   * Builds a lexicon on the heap.
   * @param keys canonical names index ids with their names index key
   * @param accepted true for the canonical ids of a (provisionally) accepted name, whose epithets are real words
   */
  public static NameLexicon heap(Iterable<Map.Entry<Integer, String>> keys, IntPredicate accepted) {
    try {
      var out = new ByteArrayOutputStream();
      write(keys, accepted, out);
      return new NameLexicon(MemorySegment.ofArray(out.toByteArray()));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Writes a lexicon file.
   * @param keys canonical names index ids with their names index key
   * @param accepted true for the canonical ids of a (provisionally) accepted name, whose epithets are real words
   */
  public static void write(Iterable<Map.Entry<Integer, String>> keys, IntPredicate accepted, File f) throws IOException {
    try (var out = new BufferedOutputStream(new FileOutputStream(f), 1 << 16)) {
      write(keys, accepted, out);
    }
  }

  private record Name(String word, String rest, int id) implements Comparable<Name> {
    @Override
    public int compareTo(Name o) {
      int c = word.compareTo(o.word);
      if (c == 0) c = rest.compareTo(o.rest);
      return c == 0 ? Integer.compare(id, o.id) : c;
    }
  }

  private static void write(Iterable<Map.Entry<Integer, String>> keys, IntPredicate accepted, OutputStream os)
    throws IOException {
    List<Name> names = new ArrayList<>();
    for (var e : keys) {
      String key = e.getValue();
      if (e.getKey() == null || !usable(key)) {
        continue;
      }
      int sp = key.indexOf(' ');
      names.add(sp < 0 ? new Name(key, "", e.getKey()) : new Name(key.substring(0, sp), key.substring(sp + 1), e.getKey()));
    }
    Collections.sort(names);
    // drop duplicates
    List<Name> uniq = new ArrayList<>(names.size());
    for (var n : names) {
      if (uniq.isEmpty() || !uniq.getLast().equals(n)) {
        uniq.add(n);
      }
    }
    names = uniq;

    List<String> words = new ArrayList<>();
    List<Integer> runs = new ArrayList<>();
    for (int i = 0; i < names.size(); i++) {
      if (words.isEmpty() || !words.getLast().equals(names.get(i).word)) {
        words.add(names.get(i).word);
        runs.add(i);
      }
    }
    if (words.size() > WORD_MASK) {
      throw new IllegalStateException("Too many distinct first words for a name lexicon: " + words.size());
    }
    runs.add(names.size());

    var blob = new ByteArrayOutputStream();
    int[] wordOffsets = new int[words.size() + 1];
    for (int i = 0; i < words.size(); i++) {
      wordOffsets[i] = blob.size();
      blob.write(words.get(i).getBytes(StandardCharsets.US_ASCII));
    }
    wordOffsets[words.size()] = blob.size();
    int[] restOffsets = new int[names.size() + 1];
    for (int i = 0; i < names.size(); i++) {
      restOffsets[i] = blob.size();
      blob.write(names.get(i).rest.getBytes(StandardCharsets.US_ASCII));
      if (blob.size() < 0) {
        throw new IllegalStateException("Name lexicon exceeds 2GB");
      }
    }
    restOffsets[names.size()] = blob.size();

    // the symmetric delete index of the first words
    long[] dels = new long[0];
    int nDel = 0;
    for (int w = 0; w < words.size(); w++) {
      for (String v : variants(words.get(w))) {
        if (nDel == dels.length) {
          dels = Arrays.copyOf(dels, Math.max(1024, dels.length * 2));
        }
        dels[nDel++] = hash39(v) << WORD_BITS | w;
      }
    }
    dels = Arrays.copyOf(dels, nDel);
    Arrays.sort(dels);

    // every epithet word of an accepted name
    long[] eps = new long[0];
    int nEp = 0;
    for (var n : names) {
      if (!n.rest.isEmpty() && accepted.test(n.id)) {
        for (String ep : n.rest.split(" ")) {
          if (nEp == eps.length) {
            eps = Arrays.copyOf(eps, Math.max(1024, eps.length * 2));
          }
          eps[nEp++] = hash64(ep);
        }
      }
    }
    eps = Arrays.stream(Arrays.copyOf(eps, nEp)).sorted().distinct().toArray();

    var out = new DataOutputStream(os);
    writeInt(out, MAGIC);
    writeInt(out, VERSION);
    writeInt(out, words.size());
    writeInt(out, names.size());
    writeInt(out, dels.length);
    writeInt(out, eps.length);
    writeLong(out, blob.size());
    writeLong(out, 0);
    writeLong(out, 0);
    for (int v : wordOffsets) writeInt(out, v);
    for (int v : runs) writeInt(out, v);
    for (var n : names) writeInt(out, n.id);
    for (int v : restOffsets) writeInt(out, v);
    for (long v : dels) writeLong(out, v);
    for (long v : eps) writeLong(out, v);
    blob.writeTo(out);
    out.flush();
  }

  private static void writeInt(DataOutputStream out, int v) throws IOException {
    out.writeInt(Integer.reverseBytes(v));
  }

  private static void writeLong(DataOutputStream out, long v) throws IOException {
    out.writeLong(Long.reverseBytes(v));
  }

  /**
   * @return true for a key that has letters and is no formula, with every character folded to ASCII
   */
  private static boolean usable(@Nullable String key) {
    return key != null && !key.isBlank() && key.indexOf('*') < 0 && !key.contains(" x ") && key.equals(key.trim());
  }

  /**
   * @return the number of names in the lexicon
   */
  public int size() {
    return nNames;
  }

  /**
   * @param key the names index key of a name that is not in the lexicon
   * @return the names of the lexicon closest to the key within the edits allowed, all of the same distance,
   *         empty if there are none
   */
  public List<Hit> fuzzy(@Nullable String key) {
    if (!usable(key) || nNames == 0) {
      return List.of();
    }
    String[] q = key.split(" ");
    for (String w : q) {
      if (w.isEmpty()) return List.of();
    }
    List<Hit> hits = new ArrayList<>();
    if (q.length == 1) {
      uninomial(q[0], hits);
      return best(hits);
    }
    int wi = findWord(q[0]);
    if (wi >= 0) {
      otherEpithet(wi, q, hits);
      if (!hits.isEmpty()) {
        return best(hits);
      }
    }
    otherGenus(q[0], key.substring(q[0].length() + 1), hits);
    return best(hits);
  }

  /**
   * One epithet of a name of the genus differs from the query.
   */
  private void otherEpithet(int wi, String[] q, List<Hit> hits) {
    boolean[] known = new boolean[q.length];
    for (int j = 1; j < q.length; j++) {
      known[j] = isEpithet(q[j]);
    }
    for (int ni = run(wi); ni < run(wi + 1); ni++) {
      String rest = rest(ni);
      if (rest.isEmpty()) continue;
      String[] rw = rest.split(" ");
      if (rw.length != q.length - 1) continue;
      int diff = -1;
      for (int j = 0; j < rw.length; j++) {
        if (!rw[j].equals(q[j + 1])) {
          if (diff >= 0) {
            diff = -2; // more than one word differs
            break;
          }
          diff = j;
        }
      }
      if (diff < 0 || known[diff + 1]) continue;
      String qw = q[diff + 1];
      String cw = rw[diff];
      int budget = epithetBudget(qw);
      if (budget == 0 || qw.charAt(0) != cw.charAt(0) || Math.abs(qw.length() - cw.length()) > budget) continue;
      int d = osa(qw, cw);
      if (d <= budget) {
        hits.add(new Hit(id(ni), d));
      }
    }
  }

  /**
   * Another genus with exactly the same epithets.
   */
  private void otherGenus(String genus, String rest, List<Hit> hits) {
    if (genusBudget(genus) == 0) return;
    for (var sw : similarWords(genus, genusBudget(genus))) {
      int lo = run(sw.word), hi = run(sw.word + 1);
      // binary search the rest within the run, which is sorted by rest
      while (lo < hi) {
        int mid = (lo + hi) >>> 1;
        if (rest(mid).compareTo(rest) < 0) lo = mid + 1; else hi = mid;
      }
      for (int ni = lo; ni < run(sw.word + 1) && rest(ni).equals(rest); ni++) {
        hits.add(new Hit(id(ni), sw.distance));
      }
    }
  }

  private void uninomial(String w, List<Hit> hits) {
    int budget = uninomialBudget(w);
    if (budget == 0) return;
    for (var sw : similarWords(w, budget)) {
      int ni = run(sw.word);
      // the run is sorted by rest, a one word name comes first
      if (rest(ni).isEmpty() && !otherRankEnding(w, word(sw.word))) {
        hits.add(new Hit(id(ni), sw.distance));
      }
    }
  }

  private record SimilarWord(int word, int distance) {}

  /**
   * @return the first words other than w within the distance and with the same first letter
   */
  private List<SimilarWord> similarWords(String w, int maxDistance) {
    Set<Integer> cands = new HashSet<>();
    for (String v : variants(w)) {
      long h = hash39(v);
      long lo = 0, hi = nDeletes;
      while (lo < hi) {
        long mid = (lo + hi) >>> 1;
        if ((del(mid) >>> WORD_BITS) < h) lo = mid + 1; else hi = mid;
      }
      for (long i = lo; i < nDeletes && (del(i) >>> WORD_BITS) == h; i++) {
        cands.add((int) (del(i) & WORD_MASK));
      }
    }
    List<SimilarWord> similar = new ArrayList<>();
    for (int c : cands) {
      String cw = word(c);
      if (cw.equals(w) || cw.charAt(0) != w.charAt(0)) continue;
      int d = osa(w, cw);
      if (d <= maxDistance) {
        similar.add(new SimilarWord(c, d));
      }
    }
    return similar;
  }

  private static List<Hit> best(List<Hit> hits) {
    if (hits.isEmpty()) return hits;
    int min = hits.stream().mapToInt(Hit::distance).min().orElseThrow();
    Map<Integer, Hit> byId = new LinkedHashMap<>();
    for (var h : hits) {
      if (h.distance == min) {
        byId.putIfAbsent(h.canonicalId, h);
      }
    }
    return List.copyOf(byId.values());
  }

  /**
   * Epithet keys are stemmed, so their length is about two letters shorter than the epithet.
   */
  static int epithetBudget(String w) {
    return w.length() < 4 ? 0 : w.length() < 10 ? 1 : 2;
  }

  static int genusBudget(String w) {
    return w.length() < 6 ? 0 : 1;
  }

  /**
   * A uninomial has no genus or epithet to confirm it, and short ones are dense: Sauria is no Saura.
   */
  static int uninomialBudget(String w) {
    return w.length() < 8 ? 0 : 1;
  }

  static boolean otherRankEnding(String w1, String w2) {
    String e1 = rankEnding(w1);
    String e2 = rankEnding(w2);
    return e1 != null && e2 != null && !e1.equals(e2);
  }

  @Nullable
  private static String rankEnding(String w) {
    for (String e : RANK_ENDINGS) {
      if (w.length() > e.length() + 2 && w.endsWith(e)) {
        return e;
      }
    }
    return null;
  }

  /**
   * @return the word and its deletions of one letter after the first
   */
  private static Set<String> variants(String w) {
    Set<String> vars = new LinkedHashSet<>();
    vars.add(w);
    for (int i = 1; i < w.length(); i++) {
      vars.add(w.substring(0, i) + w.substring(i + 1));
    }
    return vars;
  }

  /**
   * The optimal string alignment distance: insertions, deletions, substitutions and transpositions of adjacent letters.
   */
  static int osa(String a, String b) {
    int n = a.length(), m = b.length();
    int[][] d = new int[n + 1][m + 1];
    for (int i = 0; i <= n; i++) d[i][0] = i;
    for (int j = 0; j <= m; j++) d[0][j] = j;
    for (int i = 1; i <= n; i++) {
      for (int j = 1; j <= m; j++) {
        int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
        d[i][j] = Math.min(Math.min(d[i - 1][j] + 1, d[i][j - 1] + 1), d[i - 1][j - 1] + cost);
        if (i > 1 && j > 1 && a.charAt(i - 1) == b.charAt(j - 2) && a.charAt(i - 2) == b.charAt(j - 1)) {
          d[i][j] = Math.min(d[i][j], d[i - 2][j - 2] + 1);
        }
      }
    }
    return d[n][m];
  }

  private static long hash64(String s) {
    long h = 0xcbf29ce484222325L;
    for (int i = 0; i < s.length(); i++) {
      h ^= s.charAt(i);
      h *= 0x100000001b3L;
    }
    // murmur3 finalizer
    h ^= h >>> 33;
    h *= 0xff51afd7ed558ccdL;
    h ^= h >>> 33;
    h *= 0xc4ceb9fe1a85ec53L;
    h ^= h >>> 33;
    return h;
  }

  /**
   * @return a hash that packed with a word index stays a positive long, so a signed sort orders it
   */
  private static long hash39(String s) {
    return hash64(s) >>> (WORD_BITS + 1);
  }

  private boolean isEpithet(String w) {
    long h = hash64(w);
    long lo = 0, hi = nEpithets - 1;
    while (lo <= hi) {
      long mid = (lo + hi) >>> 1;
      long v = seg.get(MmapIO.LONG, epithets + 8 * mid);
      if (v < h) lo = mid + 1;
      else if (v > h) hi = mid - 1;
      else return true;
    }
    return false;
  }

  private int findWord(String w) {
    int lo = 0, hi = nWords - 1;
    while (lo <= hi) {
      int mid = (lo + hi) >>> 1;
      int c = word(mid).compareTo(w);
      if (c < 0) lo = mid + 1;
      else if (c > 0) hi = mid - 1;
      else return mid;
    }
    return -1;
  }

  private long del(long i) {
    return seg.get(MmapIO.LONG, deletes + 8 * i);
  }

  private int run(int word) {
    return seg.get(MmapIO.INT, runOff + 4L * word);
  }

  private int id(int name) {
    return seg.get(MmapIO.INT, nameIds + 4L * name);
  }

  private String word(int i) {
    return string(seg.get(MmapIO.INT, wordOff + 4L * i), seg.get(MmapIO.INT, wordOff + 4L * (i + 1)));
  }

  private String rest(int ni) {
    return string(seg.get(MmapIO.INT, restOff + 4L * ni), seg.get(MmapIO.INT, restOff + 4L * (ni + 1)));
  }

  private String string(int from, int to) {
    byte[] b = new byte[to - from];
    MemorySegment.copy(seg, MmapIO.BYTE, blob + from, b, 0, b.length);
    return new String(b, StandardCharsets.US_ASCII);
  }
}
