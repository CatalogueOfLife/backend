# Common ancestor fallback for homonym candidates

Date: 2026-12-21
Status: implemented 2026-12-21, not yet in production

## Intent

An external match query (`/match/nameusage`, `/dataset/{key}/match/nameusage`, `/match/gbif`) whose name finds
candidates but no usage gets a HIGHERRANK match from the name walk (`UsageMatcher.matchHigherRank`): the genus and
species derived from the name, then the query's classification, each matched by name. That walk fails where the
genus name is a homonym itself and the query has no classification to tell them apart, although the candidates of the
full name all sit in one genus. The candidates know where they are placed. Whichever of them the query meant, the
deepest taxon all of them sit in is right.

Seen in the GBIF impact comparison r9 (COL26.6 XR, 315557):
- `Eurycercus lamellatus`: two accepted species with different authors, both in genus 4GQ7 *Eurycercus Baird, 1843*;
  the genus name is ambiguous (a duplicate *Eurycercus O.F. Müller, 1785*) and the query has no classification. NONE
  today, the genus with the fallback.
- `Sagartia troglodytes` with classification `Other`: three synonyms of *Cereus pedunculatus* and *Cylista
  troglodytes*. NONE today, the family Sagartiidae with the fallback.
- `Arenaria serpyllifolia (Groupe)`: the parser makes `(Groupe)` a basionym author (gbif/name-parser-rust#263), which
  contradicts both candidates, *A. serpyllifolia L.* and a synonym of *A. nevadensis*, both in *Arenaria L.*; the
  genus name is also the bird genus *Arenaria Brisson*. NONE today, *Arenaria L.* with the fallback.

## Goals

- Case 1, unresolved homonyms: the candidates survive the filters but cannot be told apart
  (`UsageMatch.unresolvedHomonym`).
- Case 2, contradicted candidates: every candidate is rejected because its authorship contradicts the query's.
- Both use one rule: the ancestor is taken over all candidates of the name that fit the query's rank and do not
  conflict with its classification or taxonomic group.

## Non-goals

- No change to matches that find a usage, including ambiguous picks among duplicates of one name.
- Not for ChecklistBank's own matching (mode null: syncs, releases, the hierarchy sync's `parseAndMatch(snc, true)`).
  Only external queries in a mode that allows higher rank matches; never STRICT.
- The higher levels of the name walk keep skipping unresolved homonyms as today; the fallback applies to the queried
  name only.
- Alternatives in verbose responses stay as they are.

## Anti-goals

- Never a placement the candidates do not all share: no pick, no majority.
- Never an ancestor at domain level or above: candidates spanning kingdoms (the uninomial `Arenaria`, plant and bird)
  share only Eukaryota, which stays NONE.

## Rules

- The ancestor of a candidate is its parent chain (`getClassification()`); a synonym's chain starts above its
  accepted taxon, which is what the name stands for and no higher rank of it. The common ancestor is the deepest usage
  every chain holds, compared by id.
- It needs a KINGDOM, or a ranked usage below it, in the shared part of the chains; otherwise there is none.
- Combined with the name walk:
  - only one of them found something: that one
  - the ancestor lies below the walk's usage (the walk's usage is in the ancestor's chain, or is the ancestor; a
    synonym found by the walk counts as its accepted taxon): the ancestor
  - the walk's usage lies below the ancestor: the walk's usage
  - different branches: the walk wins, it used the query's classification
- The result is a HIGHERRANK match.

## Approaches

- Chosen: compute the common ancestor in `filterCandidates` where it ends without a usage, carry it on the
  `UsageMatch`, and combine it with the walk in `match()`.
- Rejected: recompute the candidates in `match()` from `usagesByCanonicalId`; it would repeat the rank and group
  filters, or skip them.
- Rejected: use only the unresolved homonyms (case 1); case 2 also fixes the `(Groupe)` names before the parser does.
  Its risk, a name missing from the release that shares a binomial with a name of another kingdom, is the walk's risk
  already.

## Left to the builder

- Misapplied candidates are left out of the ancestor: their chain is the taxon the name was misapplied to.
- Bare names are left out, as everywhere in the matcher.
- Verify with unit tests per case (unresolved homonym, contradicted candidates, conflict with the walk, no ancestor
  below a kingdom) and an in process replay of all r9 inputs against the r9 store, counting the rows that move.

## Outcome

- `filterCandidates` keeps the candidates that fit the rank (`placed`, only for external queries in a higher rank
  mode) and attaches their common ancestor (`UsageMatch.ancestor`) to every result without a usage; `match()` combines
  it with the walk. Tests: `UsageMatcherCommonAncestorTest`.
- A first version started a synonym's chain at its accepted taxon. The replay showed that this returns the accepted
  species of synonyms as a HIGHERRANK match (`Aconitum vulparia agg.` -> *Aconitum lycoctonum*), so the chain now
  starts above it (`acceptedTaxonIsNoAncestor`).
- When the walk finds a synonym genus and the ancestor is its accepted genus, the ancestor is returned: the same taxon,
  reported by its accepted name (`Elytrigia repens` -> *Elymus L.* instead of *Elytrigia Desv.*), as GBIF does for
  `Trientalis europaea` -> *Lysimachia*.
- In process replay of all 178,177 r9 inputs against the r9 store, on top of the rank retry fix of the same day: 106
  rows change, none to a shallower answer. 24 rows (123k occurrences) now equal GBIF; 40 (139k) are deeper than before,
  mostly a subgenus or a subfamily; 24 (140k) were NONE, 14 of them where GBIF has a match (`Gymnodiniales`, the two
  `(Groupe)` names, `Eurycercus lamellatus`); 15 (97k) report the accepted genus instead of the synonym genus; 3 (6k)
  no longer equal GBIF, two of them deeper than GBIF's answer (`Brachyura` -> Decapoda instead of Animalia).
- Later the same day the ancestor was also made to rank above the query: the species holding a subspecies is no higher
  rank match for a species aggregate whose species is a synonym of that subspecies (`Rosa vosagiaca agg.` gave the
  species *Rosa dumalis*). And a species aggregate without an aggregate usage of its name is placed among the species
  of that name, so it gets their subgenus or genus and never the species itself
  ([portal-feedback#2935](https://github.com/gbif/portal-feedback/issues/2935)).
