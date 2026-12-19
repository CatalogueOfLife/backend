# unavailable

Unavailable bare names of sources block merged names, see `SectorSyncUnavailableNamesIT` and
https://github.com/CatalogueOfLife/backend/issues/1604

Text trees have no bare names, so the test deletes the usage of every name below `Nomina` in `base` and `low`.

- `base` is a base source with two attach sectors, Membracidae and Aetalionidae. Its bare names with status
  `not established` or `rejected` and an authorship are copied into the project by the first sector synced. *Nudella*
  has no authorship, *Manuscripta prima* is a manuscript name and Microcentrini has no status: none is copied.
- `low` is a merge source of lower priority than `src`. Its nomen nudum *Chloriona glaucescens* is copied, but does not
  block the name from `src`.
- `src` is a merge source:
  - *Chloriona jegoroviensis* Vilbaste, 1980 and *Funkhouserella bituberculata* Yuan are blocked by an equal authorship.
  - *Megalocentrus* without authorship is blocked, and *Megalocentrus niger* below it is skipped with it.
  - *Anchonomorpha* Champion, 1902 and *Formosa* Ivanova, 2004 are homonyms by other authors and created.
  - *Odontochilus* Cao, 2023 is a genus, the nomen nudum a subgenus, so it is created.
  - *Dubia* without authorship is created: `base` also has the available *Dubia* Miller, 1850, outside its sectors,
    so the name cannot be told from that homonym.
  - *Chloriona vilbastei* Dlabola, 1961 is created: the nomen nudum of `base` is by the same author, but of 1960.
  - *Tibicen* Latreille, 1825 is created: the nomen nudum *Tibicen* Latreille of `base` has no year, but `base` also
    lists the available *Tibicen* Latreille, 1825 outside its sectors.

An extended release only uses bare names up to the rank of `XReleaseConfig.unavailableNamesMaxRank`, species by
default, so with that config *Megalocentrus* is created along with *Megalocentrus niger*.
