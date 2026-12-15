package life.catalogue.basgroup;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntLinkedOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

/**
 * Finds the strings that may be a single edit apart - one character inserted, deleted, substituted or two neighbours
 * transposed - without comparing every pair. Each string is filed under keys: itself and every string left after
 * deleting one of its characters. Two strings a single edit apart always share a key:
 * <ul>
 *   <li>insertion or deletion: the shorter string is a key of the longer one, guandongensis of guangdongensis</li>
 *   <li>substitution: deleting the changed character from both leaves the same string, recta and tecta give ecta</li>
 *   <li>transposition: deleting the same one of the swapped characters from both, kaohsiungensis and kaohsiungnesis
 *   give kaohsiungnsis</li>
 * </ul>
 * Sharing a key does not prove a single edit, abcd and xacd share acd, so callers verify the candidates.
 * Keys are kept as 64 bit hashes, not strings: a collision only adds a candidate the verification rejects.
 * This is the symmetric deletion approach of SymSpell, limited to a single deletion.
 */
public class OneEditIndex {
  private final Long2ObjectOpenHashMap<IntArrayList> buckets = new Long2ObjectOpenHashMap<>();

  /**
   * Returns the ids of all strings added before that may be a single edit apart from the given one,
   * then adds it under the given id.
   *
   * @return the candidate ids in the order they were added, each once
   */
  public IntSet addAndFind(int id, String s) {
    IntSet candidates = new IntLinkedOpenHashSet();
    file(id, hash(s, -1), candidates);
    for (int i = 0; i < s.length(); i++) {
      file(id, hash(s, i), candidates);
    }
    return candidates;
  }

  private void file(int id, long key, IntSet candidates) {
    var ids = buckets.get(key);
    if (ids == null) {
      ids = new IntArrayList(1);
      buckets.put(key, ids);
    } else {
      for (int i = 0; i < ids.size(); i++) {
        int other = ids.getInt(i);
        if (other != id) {
          candidates.add(other);
        }
      }
    }
    // a string can produce the same key twice, e.g. deleting either l of alba
    if (ids.isEmpty() || ids.getInt(ids.size() - 1) != id) {
      ids.add(id);
    }
  }

  /**
   * 64 bit FNV-1a hash of the string with the character at the given position left out, none for -1.
   */
  static long hash(String s, int skip) {
    long h = 0xcbf29ce484222325L;
    for (int i = 0; i < s.length(); i++) {
      if (i == skip) continue;
      h ^= s.charAt(i);
      h *= 0x100000001b3L;
    }
    // the full string and the deletions share one key space: a shorter string has to meet the deletions of a longer one
    return h;
  }

  public int size() {
    return buckets.size();
  }
}
