# Registering datasets in GBIF

ChecklistBank can register an external dataset in the GBIF registry itself and keep the GBIF record up to date.
This gives checklist authors a route into GBIF when they have no IPT: they upload their data to ChecklistBank, or
let ChecklistBank import it from a URL, and register it from there. The design and its background are in
[2026-11-11-gbif-dataset-registration.md](2026-11-11-gbif-dataset-registration.md) and issue #1438.

## Who may register what

Two roles let a user act for a GBIF organisation. Both are granted by ChecklistBank admins and are independent of
each other:

| Role | User field | Grants |
|---|---|---|
| Organisation publisher | `orgPublisher` | Register datasets in GBIF under the organisation. It gives no access to any dataset. |
| Organisation editor | `orgEditor` | Read and edit all **external** datasets published by the organisation. Projects and releases are never included. |

Admins grant and revoke them with `POST` and `DELETE` on `/user/{key}/orgPublisher/{publisherKey}` and
`/user/{key}/orgEditor/{publisherKey}`:
- Granting checks that the organisation exists in GBIF, and stores it as a publisher so its title can be shown.
- Revoking changes nothing else, and no dataset is deregistered.

An admin grants the publisher role only once the organisation has agreed. That agreement is obtained outside
ChecklistBank.

To register a dataset, a user needs write access to it, normally because they created it, plus the organisation
publisher role for the chosen organisation. Admins may register any dataset under any organisation.

## What can be registered

The dataset must be:
- external, i.e. an upload or a URL import, and not a project, release or temporary dataset;
- public;
- licensed CC0, CC BY or CC BY-NC;
- not in GBIF already;
- imported successfully at least once, from a zip archive in a format GBIF knows: ColDP, DwC-A, ACEF or TextTree.

## The API

| Request | Who | Does |
|---|---|---|
| `POST /dataset/{key}/gbif` | editors of the dataset | Registers it. The body is `{"publisherKey": "<organisation>", "acceptTerms": true}`; `acceptTerms` confirms the [GBIF data publisher agreement](https://www.gbif.org/terms/data-publisher). |
| `GET /dataset/{key}/gbif` | editors of the dataset | The registration: the GBIF key, the organisation, who registered it and when, and any GBIF_REGISTRY command still waiting or failed. `registration` is null if the dataset is not registered from ChecklistBank. `enabled` says whether this server can register datasets at all. |
| `PUT /dataset/{key}/gbif/publisher/{publisherKey}` | admins | Moves the dataset to another organisation. |
| `DELETE /dataset/{key}/gbif` | admins | Deregisters it, which deletes it in GBIF. |
| `POST /dataset/{key}/gbif/sync` | admins | Updates the GBIF record and asks GBIF to crawl again. |

Registering answers 503 unless `gbif.installationKey`, `gbif.username`/`gbif.password` and `apiURI` are all
configured. The `enabled` flag of the status reports exactly that, and the ChecklistBank UI offers no registration
while it is false.

Whether ChecklistBank registered a dataset in GBIF is public:
- **On the dataset:** `GET /dataset/{key}` and the dataset search results carry `gbifRegistered`, the time it was
  registered, or nothing if ChecklistBank did not register it. Datasets synced from GBIF have a `gbifKey`, but no
  `gbifRegistered`.
- **In the search:** `GET /dataset?gbifRegistered=true` lists the datasets ChecklistBank registered in GBIF, and `false`
  lists all the others.

The time comes from the `gbif_registration` record, so it is gone once the dataset is deregistered, and the time of a
new registration is shown after that.

## What GBIF gets

- **The dataset:** a GBIF checklist published by the chosen organisation and hosted by ChecklistBank's GBIF installation,
  `gbif.installationKey` (the "ChecklistBank" HTTP installation in production). It is created with the dataset's
  ChecklistBank DOI, so GBIF mints none.
- **A data endpoint:** `{apiURI}/dataset/{key}/archive.zip`. Without an attempt this serves the original archive of
  the last successful import, so a broken upload never reaches GBIF. Its type follows the format of that import:

  | Format of the import | GBIF endpoint type |
  |---|---|
  | ColDP | `COLDP` |
  | DwC-A | `DWC_ARCHIVE` |
  | ACEF | `ACEF` |
  | TextTree | `TEXT_TREE` |

  ChecklistBank generates no exports for GBIF.
- **An EML endpoint:** `{apiURI}/dataset/{key}.xml`, the metadata as ChecklistBank holds it, edits in ChecklistBank
  included.
- **Conditional requests:** both endpoints send `Last-Modified` and answer an unchanged `If-Modified-Since` with
  `304 Not Modified`.
  - The archive dates from the time its import attempt finished, not the file's modification time. While that import
    is still running it has no date and is served in full.
  - The EML dates from the latest of the dataset's `created`, `modified`, `imported` and `deleted`. The same date
    applies to the YAML, CSL-JSON and BibTeX of `/dataset/{key}`, but not to its JSON: that also carries values that
    change without any timestamp being touched, like the size of a project.
- **The EML document:** on registration and after every successful import ChecklistBank also uploads the EML the
  endpoint serves (`POST /dataset/{gbifKey}/document`), so GBIF shows the current metadata whatever the format, see
  [The EML of every dataset with a GBIF key](#the-eml-of-every-dataset-with-a-gbif-key).
- **An identifier:** `CLB_DATASET_KEY`, with the ChecklistBank dataset key.

GBIF's crawler only crawls the endpoint it ranks highest, COLDP before EML before DWC_ARCHIVE, and it cannot crawl
TEXT_TREE or ACEF. The GBIF registry takes a dataset's metadata from the highest ranked document it holds, and EML ranks
above the `metadata.yaml` of a ColDP archive. So:
- For DwC-A, TextTree and ACEF datasets GBIF crawls the EML endpoint, which also passes on edits made in ChecklistBank
  between imports.
- For ColDP datasets GBIF crawls the ColDP archive and keeps showing the EML uploaded last, on registration or by the
  last import. Edits made in ChecklistBank between imports do not reach GBIF. We asked GBIF on #1438 to read the EML
  endpoint for ColDP datasets too.

## Keeping GBIF up to date

Every change is passed to GBIF through the outbox, as a `GBIF_REGISTRY` command keyed by the dataset key. It is
written in the transaction of the change, and requests for the same dataset merge into one command. A run:
- updates the organisation and DOI of the GBIF record;
- makes its endpoints exactly the data and EML endpoints above;
- adds the identifier;
- asks GBIF to crawl.

What requests a command:
- **Registering the dataset:** a command straight away, which also uploads the EML document first.
- **Moving it to another organisation:** a command straight away.
- **A new import:** a command straight away, also when the dataset's metadata is locked, which also uploads the EML
  document first.
- **A metadata edit:** a command after `gbif.registryUpdateDelay` seconds, 300 by default, so a burst of edits is
  passed on once.
- **Deleting the dataset or deregistering it:** a command that deletes the GBIF record. The registration keeps the GBIF
  key, which a dataset deletion removes from the dataset.

The commands of registered datasets wait while registering is not configured. A request GBIF refuses with a 4xx other
than 429 fails the command for good, for example bad credentials or a record deleted in GBIF. Fix the cause, then retry it under
`/admin/outbox`. Outages, 429 and 502-504 are retried.

While a dataset is registered it cannot be made private or given another licence than CC0, CC BY or CC BY-NC. Its
GBIF key and organisation are only changed through the endpoints above.

Creating the GBIF dataset is the one step that runs on the request rather than through the outbox. If recording the
registration fails afterwards, the GBIF dataset is deleted again. A timeout in the creation call itself, though, can
leave a GBIF dataset that ChecklistBank never learnt the key of. Each full GBIF registry sync logs every dataset
hosted by ChecklistBank's installation that no ChecklistBank dataset carries ("is hosted by ChecklistBank, but no
dataset carries its key"); delete those orphans in GBIF by hand.

## The EML of every dataset with a GBIF key

The metadata in GBIF and ChecklistBank should not drift apart for days. So after every successful import of a public
dataset with a GBIF key, ChecklistBank uploads its EML to the GBIF record, also when ChecklistBank did not register the
dataset itself:
- **Datasets synced from GBIF:** published by others, mostly through an IPT.
- **Hand registrations:** datasets registered under ChecklistBank's installation by hand.

The upload goes through the same `GBIF_REGISTRY` command, which for these datasets changes nothing else of the GBIF
record and requests no crawl. It is only done if `gbif.bidirectional` is on, the switch that also writes their dataset
keys back to GBIF. A dataset deleted in GBIF is skipped. An import whose archive did not change ends before the data is
loaded and uploads nothing.

**The DOI:** both systems share the ChecklistBank DOI. GBIF makes the first DOI of an uploaded EML the dataset's DOI,
and our EML lists the dataset's ChecklistBank DOI first, which an import never changes. So the first upload replaces
the GBIF DOI of a dataset synced from GBIF:
- GBIF keeps its own DOI registered at DataCite, marked as the previous version of ours.
- It lists it as an alternate identifier of the dataset.
- Later uploads change nothing about the DOI.

Should the publisher's own EML carry a DOI, each crawl of it by GBIF switches the GBIF DOI to that one, and our next
upload switches it back.

**Effect on the publisher's EML:** GBIF keeps one EML document per dataset. The upload replaces the one GBIF's
crawler took from the publisher's archive, until the next crawl of that archive replaces it in turn.
ChecklistBank's EML holds less than an IPT's:
- coverages are free text only;
- there is no temporal coverage, methods, project or maintenance;
- contacts come as ChecklistBank's creators, editors, publisher, contact and contributors, and GBIF replaces all
  contacts of the record with them.

## The GBIF registry sync

The GBIF registry sync never touches a GBIF dataset hosted by ChecklistBank's installation: it does not create, update,
write back to or delete one. It does not link one to a dataset by its `CLB_DATASET_KEY` either, as the COL record is
hosted there and names a release. This also protects the datasets registered by hand under the installation before.
The full sync's deletion of datasets that disappeared from GBIF skips registered datasets as well. A blocked dataset
in `gbif.blockedDatasets` is still deleted, and if it was registered from ChecklistBank that deletion reaches GBIF.
If GBIF could not be read completely, because a page kept failing or there are more datasets than the pager reads, the full
sync deletes no dataset at all: one it did not see may still exist. The next complete sync catches up.

## Configuration

```yaml
apiURI: https://api.checklistbank.org
gbif:
  api: https://api.gbif.org/v1/
  username: ...                       # registry account with registry_admin rights
  password: ...
  installationKey: 3298f964-ee79-44d3-9ac3-4236aa62c5f9   # the ChecklistBank installation
  registryUpdateDelay: 300            # seconds
  bidirectional: true                 # write dataset keys and the EML of imports to datasets synced from GBIF
```

The outbox commands run on the app whose `Outbox` component is started.
