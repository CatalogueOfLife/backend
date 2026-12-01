# Equal authorship rescues a genus between overlapping groups

Date: 2026-12-01
Status: implemented on master, not yet deployed.
Issue: https://github.com/CatalogueOfLife/data/issues/1909

## Problem

The extended release (XR) has the radiolarian genera of the base release twice. *Lophophaena* Ehrenberg, 1847 is in
Radiozoa (5GMH) and again directly under Animalia, provisionally accepted, merged from ZooBank. The species of other
merge sources then end up in one of the two copies, or in incertae sedis. COL26.9 XR, COL26.10 XR and COL26.11 XR
(317037) are all the same.

ZooBank (dataset 2037) is a flat nomenclator: its genera are roots without any classification. Its merge sector 2278
targets the kingdom Animalia, so the only group a merge sees for a ZooBank genus is Animals. The zoological code covers
the radiolarians, foraminifers and ciliates that COL has in the protists. Their genera are disparate to Animals, and
merges keep the group veto strict ([2026-10-15-group-veto.md](2026-10-15-group-veto.md)). An equal authorship
overruled that veto for bi- and trinomials only, so every protist genus ZooBank lists was created a second time.

The job log of the XR shows it plainly:
```
2037 Lophophaena Ehrenberg, 1847 matches [NONE]
2037 Created PROVISIONALLY_ACCEPTED GENUS usage Lophophaena Ehrenberg, 1847 ... with parent ACCEPTED KINGDOM N
```

Extent in 317037:
- 8,202 usages hang directly under Animalia.
- 54 of a random sample of 150 of those genera share their name with another genus of the release, 52 of them in
  Chromista or Protozoa: radiolarians, foraminifers, ciliates, *Eimeria*, *Vorticella*, *Globigerina*. That makes
  roughly 2.7k duplicated genera.
- 31 of the 54 carry the identical authorship string. Most of the others only differ by a year (Haeckel 1881/1882),
  diacritics, or "et al." against the full author team.

Trubovitz2022 (dataset 286001) made it worse. It gives no classification above its genera and codes its radiolarians
botanical. Facing two zoological candidates, the code filter of the matcher removes both, the genus is not created
without a placement, and its species land in incertae sedis. That source is on `sourceDatasetExclusion` now, which
also deletes its existing merge sector on the next XR. A single candidate is never filtered by code, so the case does
not recur once the duplicates are gone.

## Decision

`UsageMatcher.groupFit` treats a disparate candidate of a uninomial as SOFT, not CONFLICT, if:
- its group **overlaps** the query's (`TaxGroup.overlaps`: Protists~Animals, Protists~Fungi, Fungi~Plants, with the
  declared group or anything below it), and
- the authorship compares **EQUAL**.

SOFT stays the rescue it is for binomials. It survives only if no candidate of a compatible group is left, so a
genus already in place under the animals still wins, and nothing that could be a real homonym is ever preferred to
it. It applies to merges and to read-only matching alike.

- **EQUAL, not PROBABLY_EQUAL or "not DIFFERENT".** `AuthorComparator` already calls years up to 11 apart equal when
  the authors agree closely, and a missing year as well. So "Haeckel, 1882" matches "Haeckel, 1881". PROBABLY_EQUAL
  only adds bracketed authors, which genera do not have. "Not DIFFERENT" would mainly add genera without any
  authorship, joining a protist genus on its bare name. That is the false merge the strict veto exists to prevent.
- **Overlapping groups only.** A plant and an animal genus of the same name are homonyms, which the codes allow,
  whatever their authorship. Between protists and animals, an equal author and year is the same name.
- **No restriction to a query known only by its kingdom.** The SOFT fallback already protects the usage in place. A
  protist genus a source files under its insect host or vector is better joined to the protist genus than created
  under the insects.

## Not done

- ZooBank genera without any authorship remain duplicates. Rescuing a missing authorship ("not DIFFERENT") was
  explored on 317037 and declined for now. That release has 2,714 genus names in two overlapping groups:

  | | equal authorship | different | missing on one side |
  |---|---|---|---|
  | one genus unplaced, directly under a kingdom | 2,205 | 92 | 134 |
  | both genera placed in a family | 6 | 221 | 56 |

  - **Placed genera:** these are real homonyms, such as the rotifer *Brachionus* Pallas, *Himantopus* and *Mitra*
    against ciliate genera of the same name. Relaxing would join them.
  - **Unplaced genera:** these are nearly all duplicates, but relaxing would add only the 134 genera and about 78
    species, most of them authored ZooBank species against unauthored base protist species.
  - **Risk among the unplaced:** in a sample of the 92 pairs with differing authorship, about a third were real
    homonyms. Nearly all of those were a zoological protist against a botanical alga: *Uronema*, *Urospora*,
    *Diplosphaera*, *Coronosphaera*. Fungi~Plants has the same problem (*Laestadia*, *Helicia*).

  If it is ever needed, the narrow form would rescue a missing authorship only when all of these hold:
  - the query's group is top level, known only from the sector target;
  - both names have the same code;
  - the groups are Animals~Protists only;
  - the authorship is never DIFFERENT;
  - the candidate stays SOFT.
- The code filter can still remove every candidate when several of another code exist. With the duplicates gone, this
  should rarely matter.
- The ids the duplicates had in earlier releases (Q6D99, VMHGN, …) disappear. `ArchiveRedirectJob` can redirect them:
  `NameIdentity` keeps a pairing across groups when the authorship agrees.
