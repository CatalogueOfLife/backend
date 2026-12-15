A source usage matching a project usage of another status still adds what the shared name lacks, but nothing about
the taxon and never the authorship or rank, see https://github.com/CatalogueOfLife/backend/issues/1429

| Name | Project | Source | Result |
|---|---|---|---|
| `Helix pomaria Müller, 1774` | synonym | accepted, published in and holotype | the synonym's name gets both |
| `Helix lucorum Linnaeus, 1758` | accepted | synonym, published in | the accepted name gets it |
| `Helix sylvatica` | synonym without authorship | accepted, `Draparnaud, 1801`, published in | gets the published in, stays without authorship |
| `Helix taurica Krynicki, 1833` | - | accepted | created by the merge |

`expected.txtree` shows that no authorship was taken over, `crossstatusValidate()` the references and type material.
