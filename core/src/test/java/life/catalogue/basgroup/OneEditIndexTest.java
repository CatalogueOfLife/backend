package life.catalogue.basgroup;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class OneEditIndexTest {

  @Test
  public void candidates() {
    var names = List.of(
      "Acrotona guangdongensis",   // 0
      "Acrotona guandongensis",    // 1 deletion
      "Bolitochara recta",         // 2
      "Bolitochara tecta",         // 3 substitution
      "Oxypoda kaohsiungensis",    // 4
      "Oxypoda kaohsiungnesis",    // 5 transposition
      "Gyrophaena guadalupensis",  // 6
      "Gyrophaena guadelupensis",  // 7 substitution
      "Aus alba",                  // 8
      "Aus alba",                  // 9 the same string
      "Agrilus barberi",           // 10
      "Agrilus barberoi",          // 11 insertion
      "Agrilus barkeri",           // 12 substitution of barberi, two edits from barberoi
      "Thiasophila wickhami",      // 13
      "Thyasophila wickhami",      // 14 the genus
      "Xus yus"                    // 15 nothing near
    );
    var idx = new OneEditIndex();
    var found = new java.util.ArrayList<Set<Integer>>();
    for (int i = 0; i < names.size(); i++) {
      found.add(idx.addAndFind(i, names.get(i)).intStream().boxed().collect(Collectors.toSet()));
    }
    assertEquals(Set.of(), found.get(0));
    assertEquals(Set.of(0), found.get(1));
    assertEquals(Set.of(2), found.get(3));
    assertEquals(Set.of(4), found.get(5));
    assertEquals(Set.of(6), found.get(7));
    assertEquals(Set.of(8), found.get(9));
    assertEquals(Set.of(10), found.get(11));
    // barberi is a single edit away, barberoi two and shares no key with it
    assertEquals(Set.of(10), found.get(12));
    // a candidate is not proven to be a single edit apart: abcd and xacd share the key acd - callers verify
    var idx2 = new OneEditIndex();
    idx2.addAndFind(1, "abcd");
    assertEquals(Set.of(1), idx2.addAndFind(2, "xacd").intStream().boxed().collect(Collectors.toSet()));
    assertEquals(Set.of(13), found.get(14));
    assertEquals(Set.of(), found.get(15));
  }

  @Test
  public void everySingleEditIsFound() {
    String s = "kaohsiungensis";
    String letters = "abcdefghijklmnopqrstuvwxyz";
    for (int i = 0; i <= s.length(); i++) {
      for (char c : letters.toCharArray()) {
        assertFound(s, s.substring(0, i) + c + s.substring(i));                       // insertion
        if (i < s.length()) assertFound(s, s.substring(0, i) + c + s.substring(i + 1)); // substitution
      }
      if (i < s.length()) assertFound(s, s.substring(0, i) + s.substring(i + 1));       // deletion
      if (i < s.length() - 1) assertFound(s, s.substring(0, i) + s.charAt(i + 1) + s.charAt(i) + s.substring(i + 2)); // transposition
    }
  }

  private static void assertFound(String s1, String s2) {
    var idx = new OneEditIndex();
    idx.addAndFind(1, s1);
    assertEquals(s1 + " vs " + s2, Set.of(1), idx.addAndFind(2, s2).intStream().boxed().collect(Collectors.toSet()));
  }
}
