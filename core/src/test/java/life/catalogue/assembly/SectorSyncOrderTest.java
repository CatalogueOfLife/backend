package life.catalogue.assembly;

import life.catalogue.api.model.Sector;
import life.catalogue.api.model.SimpleNameLink;

import org.gbif.nameparser.api.Rank;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;

import javax.annotation.Nullable;

import org.junit.Test;

import static life.catalogue.api.model.Sector.Mode;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class SectorSyncOrderTest {
  private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 1, 12, 0);

  private static Sector sector(int id, Mode mode, @Nullable Integer priority, @Nullable Rank targetRank, @Nullable String target) {
    Sector s = new Sector();
    s.setId(id);
    s.setDatasetKey(3);
    s.setMode(mode);
    s.setPriority(priority);
    if (target != null) {
      s.setTarget(SimpleNameLink.of(target, null, targetRank));
    }
    return s;
  }

  private static List<Integer> ids(List<Sector> sectors) {
    return sectors.stream().map(Sector::getId).collect(Collectors.toList());
  }

  /**
   * The Archis project: attach sectors by the rank of their target, then the hierarchy sector that has no priority,
   * then the merges by priority.
   */
  @Test
  public void archis() {
    List<Sector> sectors = new ArrayList<>(List.of(
      sector(8, Mode.MERGE, 1, Rank.DOMAIN, "Eukaryota"),
      sector(5, Mode.HIERARCHY, null, null, null),
      sector(3, Mode.ATTACH, null, Rank.KINGDOM, "Plantae"),
      sector(7, Mode.MERGE, 2, Rank.DOMAIN, "Eukaryota"),
      sector(1, Mode.ATTACH, null, Rank.KINGDOM, "Animalia"),
      sector(4, Mode.ATTACH, null, Rank.DOMAIN, "Eukaryota"),
      sector(2, Mode.ATTACH, null, Rank.FAMILY, "Poaceae")
    ));
    assertEquals(List.of(4, 1, 3, 2, 5, 8, 7), ids(SectorSyncOrder.sort(sectors)));
  }

  /**
   * Whatever order the sectors come in: attach and union by target with their priority ignored, hierarchy sectors
   * without a priority, then hierarchy and merge sectors by priority, merges without a priority last by id.
   */
  @Test
  public void order() {
    List<Sector> sectors = new ArrayList<>(List.of(
      sector(1, Mode.UNION, 18, Rank.FAMILY, "Chrysididae"),
      sector(2, Mode.ATTACH, 1, Rank.GENUS, "Chrysis"),
      sector(3, Mode.ATTACH, null, Rank.ORDER, "Hymenoptera"),
      sector(4, Mode.ATTACH, null, null, null),
      sector(10, Mode.HIERARCHY, null, null, null),
      sector(11, Mode.HIERARCHY, 5, null, null),
      sector(20, Mode.MERGE, 2, Rank.FAMILY, "Chrysididae"),
      sector(21, Mode.MERGE, 7, Rank.FAMILY, "Chrysididae"),
      sector(22, Mode.MERGE, null, Rank.FAMILY, "Chrysididae"),
      sector(23, Mode.MERGE, null, Rank.KINGDOM, "Animalia")
    ));
    final List<Integer> expected = List.of(3, 1, 2, 4, 10, 20, 11, 21, 22, 23);
    Random rnd = new Random(1770);
    for (int i = 0; i < 20; i++) {
      Collections.shuffle(sectors, rnd);
      assertEquals(expected, ids(SectorSyncOrder.sort(sectors)));
    }
  }

  /**
   * A hierarchy sector is out of date once a sector that is synced before it was synced later.
   */
  @Test
  public void staleHierarchySectors() {
    final Sector attach = sector(1, Mode.ATTACH, null, Rank.KINGDOM, "Animalia");
    final Sector hierarchy = sector(5, Mode.HIERARCHY, null, null, null);
    final Sector merge = sector(8, Mode.MERGE, 1, Rank.DOMAIN, "Eukaryota");
    final List<Sector> sectors = List.of(merge, hierarchy, attach);
    final Map<Integer, LocalDateTime> synced = new HashMap<>();

    // nothing synced at all
    assertTrue(SectorSyncOrder.staleHierarchySectors(sectors, synced).isEmpty());

    // the hierarchy sector was never synced, but a sector before it was
    synced.put(1, T0);
    var stale = SectorSyncOrder.staleHierarchySectors(sectors, synced);
    assertEquals(1, stale.size());
    assertEquals(5, (int) stale.get(0).hierarchy().getId());
    assertEquals(1, (int) stale.get(0).later().getId());

    // in order
    synced.put(5, T0.plusMinutes(5));
    assertTrue(SectorSyncOrder.staleHierarchySectors(sectors, synced).isEmpty());

    // a merge behind the hierarchy sector can be synced any time
    synced.put(8, T0.plusDays(3));
    assertTrue(SectorSyncOrder.staleHierarchySectors(sectors, synced).isEmpty());

    // the attach sector is synced again
    synced.put(1, T0.plusDays(1));
    stale = SectorSyncOrder.staleHierarchySectors(sectors, synced);
    assertEquals(1, stale.size());
    assertEquals(5, (int) stale.get(0).hierarchy().getId());
    assertEquals(T0.plusMinutes(5), stale.get(0).hierarchySynced());
    assertEquals(1, (int) stale.get(0).later().getId());
    assertEquals(T0.plusDays(1), stale.get(0).laterSynced());

    // a merge with a priority before the one of the hierarchy sector precedes it
    hierarchy.setPriority(2);
    synced.put(1, T0);
    stale = SectorSyncOrder.staleHierarchySectors(sectors, synced);
    assertEquals(1, stale.size());
    assertEquals(8, (int) stale.get(0).later().getId());
  }
}
