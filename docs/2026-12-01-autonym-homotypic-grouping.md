# Autonyms in the homotypic grouping

Date: 2026-12-01
Status: on master since 2026-12-01, not deployed. `HomotypicConsolidatorAutonymIT` and the other consolidator ITs pass.

Issue: [data#1895](https://github.com/CatalogueOfLife/data/issues/1895)

## Problem

COL26.11 XR (317037) has two accepted autonyms under *Lamium galeobdolon* (L.) L. (`6NVWR`):

- *Lamium galeobdolon* subsp. *galeobdolon* (`5J8VM`), from source dataset 2004;
- *Lamiastrum galeobdolon* subsp. *galeobdolon* (`DJYMV`), from the UKSI merge sector, flagged `PARENT_NAME_MISMATCH`.

UKSI accepts *Lamiastrum galeobdolon*. The merge matched it to the existing homotypic synonym *Lamiastrum galeobdolon*
(L.) Ehrend. & Polatschek and attached its children to the accepted *Lamium galeobdolon*, autonym included. The
consolidation of species does the same: a species it turns into a synonym hands its accepted autonym to the accepted
name, which may already have one.

The homotypic grouping never saw these. `HomotypicConsolidator` dropped every autonym before grouping, and
`BasionymSorter` ignores names without authorship anyway.

## Rule

An autonym shares the type of its species, so two autonyms of one rank are homotypic exactly when their species are.
The grouping already decides that for the species, *Lamiastrum galeobdolon* (L.) Ehrend. & Polatschek and *Lamium
galeobdolon* (L.) L. both carry the basionym author L.

The consolidator keeps the infraspecific autonyms of a family aside, still out of the basionym grouping, and tracks them in its
usage map, so they move along when their species becomes a synonym. Once all groups are consolidated, for every group
with a primary usage, single name groups included:

- the accepted name of the primary must be an accepted species and a member of the group itself;
- the target is its one accepted autonym of a given rank, in its own genus and epithet;
- every other accepted autonym of that rank under it whose normalised epithet is the group's and whose genus has a
  species in this group, and in no other group of the epithet, becomes a synonym of the target with
  `HOMOTYPIC_CONSOLIDATION`. It is deleted if the target already has a synonym of that label.

Priorities play no part: the autonym of the accepted species is right whichever source it came from.

The expected tree of the existing `HomotypicConsolidatorIT` changed in two places, both autonyms of a species the
consolidation turned into a synonym: *Nervus venustus venustus* is now a synonym of *Acanthocyclops venustus venustus*, and
*Itea mengii mengii* Zaddach, 1844 one of *Haplophthalmus mengii mengii*. Both used to stay accepted next to them.

## Size

In COL26.11 XR, 3,869 accepted infraspecific usages are flagged `PARENT_NAME_MISMATCH`, and 2,398 of them are
autonyms:

| case | autonyms | rule |
|---|---|---|
| genus differs, the accepted species has its own autonym of that rank | 366 | synonymised. In 360 of them the autonym's species is in the XR, as a synonym of the parent or of its autonym |
| genus and epithet differ, own autonym present | 111 | only genus spellings and epithet gender forms, the rest is heterotypic |
| epithet differs, e.g. *Ophrys eleonorae* subsp. *eleonorae* under *O. fusca* | 661 | kept, heterotypic |
| genus differs, no autonym of the accepted species, e.g. *Pachycondyla soror soror* under *Boltonopone soror* | 905 | kept |

## Not done

- **No target autonym.** Creating the autonym in the accepted genus would fix these 905 placements. It is a new name,
  not a duplicate, so it was left out.
- **Heterotypic autonyms**, those of a species COL treats as a heterotypic synonym. Their place is a taxonomic
  question, not a nomenclatural one.
- **Authorless names other than autonyms.** The UKSI *Lamiastrum galeobdolon* var. *montanum* and var. *variegatum* of the
  same issue have no authorship and stay where the merge put them. The grouping has nothing to compare them by.
- **Ambiguous genera.** When a genus has species in two groups of one epithet, nothing is touched, as it is unclear
  which species the autonym belongs to.
