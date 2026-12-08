Merges write out numerals in the epithets of zoological names in Latin, as ICZN Art. 32.5.2 requires, and keep every
other spelling as the name first came in. The names index gives numeral and Latin spellings, and umlauts and their
transcriptions in epithets of personal and place names, the same key, so they match each other anyway.
See https://github.com/CatalogueOfLife/data/issues/1916

- `Libellula 4-maculata Linnæus, 1758` is the existing `Libellula quadrimaculata Linnaeus, 1758`
- the synonym `Cimex 4-spinosus` is the existing synonym `Cimex quadrispinosus`
- `Hister 4-maculatus` is new and created as `Hister quadrimaculatus`, its synonym `Hister 4-punctatus` as
  `Hister quadripunctatus`, both flagged with NUMERAL_EPITHET_CORRECTED
- the project has `Ochyromera 4-maculata`, as names of the base release are never corrected, so the source name merges
  into it
- `c-album` keeps its hyphen, `Helix 45-maculata` has a numeral without a Latin prefix and stays as it is
- `Pecten striato-radiatus`, `Helix lópezi` and `Helix mülleri` keep their spelling
- the second, lower priority source `src2` has `Helix muelleri`, which merges into the existing `Helix mülleri` and
  leaves it as it is
- botanical names are not touched: `Capsella bursa-pastoris`

`numerals-off` merges the same sources with `numeralEpithetCorrection: false`: only the Hister names keep their
numerals.
