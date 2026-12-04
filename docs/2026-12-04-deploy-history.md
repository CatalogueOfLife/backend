# Deploy history and the public API changelog

Date: 2026-12-04
Status: implemented on `feat/deploy-history`, not deployed.

## Intent
Prod runs master snapshots. `deploy/redeploy.sh` downloads `LATEST_SNAPSHOT`, so there is no version a client could
quote. Nothing durable recorded which commit went live when:
- the Jenkins job `col-prod-deploy` keeps its last 10 builds only;
- `GET /version` names the running commit and nothing before it.

API clients therefore could not follow changes. Two things fix that:
1. The backend records every deploy in its own database and serves the history at `GET /version/history`.
2. `docs/API-CHANGELOG.md` lists every change a client can notice. It is organised by those deploys, by date and
   commit hash, since there are no versions.

## Design
- **Table `deploy`:** `started`, `commit_id`, `commit_time`, `build_version`. Every time is in UTC, `started` included,
  which defaults to `now() AT TIME ZONE 'UTC'`. Rows are read ordered by `started`, never by `id`, because the backfill
  inserts old deploys after the first self recorded one.
- **Recording:** `AdminResource.startAll` (and `restartAll`) records the deploy in a `finally`. This is the blue-green
  switch: `redeploy.sh` stops all components of the old app, then starts all of the new one.
  - It is in a `finally` because `ManagedService.startAll` rethrows a failed component, and the deploy goes live
    regardless.
  - `DeployMapper.insertIfChanged` only inserts when the latest deploy runs another commit. Restarts, a names index
    swap or `reset-dev.sh` therefore add nothing, while a rollback adds a row.
  - `DeployDao.record` never throws. Without `git.properties` (an IDE run) or without the table (prod before the DDL),
    it logs and returns.
  - The ro, matching and bundle servers never call start-all, so they never record anything.
- **Endpoint:** `GET /version/history?minHours=` is served by the rw and ro servers. The ro server reads the pg2 replica
  of a tiny table.
  - It is not cached. `/version` matches the static paths of `CacheControlResponseFilter`, and the deploy only purges
    the exact `/version` url.
  - The matching server has no database and answers 404. A bundle has the table, but empty.
- **Squash:** `DeployDao.squash` turns the deploys into periods.
  - A deploy live for less than `minHours` is folded into its successor. The period keeps the start of the first deploy
    it stands for and the commit of the last, since the folded changes have been live from that start.
  - The current deploy is never folded away. Neighbouring periods of one commit merge afterwards, so A, B for an hour,
    A again is one period of A. A replacement that lasted stays: A, B for two days, A again is three periods.
  - `minHours` defaults to 0, which lists every deploy. The changelog uses 24.
- **Changelog upkeep:** a commit that changes the public API adds its entry under `## Not yet in production` in the same
  commit. The next person to edit the file stamps the deployed entries first: they read
  `/version/history?minHours=24`, then move the entries the live commit already contains under a heading
  `## <liveSince date> · <short sha>`.

## Reconstructing the history
The changelog goes back to v1.0.0 (2026-03-25). Three sources reconstruct the deploys:
- **`api_logs` on pg1:** the rw server logs every request, including the deploy script's
  `POST http://localhost:<port>/admin/component/{stop,start}-all`, and the table is never pruned. Its dates turned out
  to be UTC, matching the Jenkins build times to within a minute.
  - A deploy is a start-all that follows a stop-all on another port, or a start-all on a new port. The port alone is not
    enough: after the failed deploy #968, #969 went back to the port of #967.
  - That gives 165 deploys from 2026-03-01 to 2026-12-03, 151 of them of a new commit, and 15 restarts.
- **Nexus snapshots:** they are kept from 2026-08-18 on, and the first deploy after that was on 2026-08-20. A deploy
  downloads the newest snapshot, which is published at least 50 seconds before its start-all. Each snapshot jar's
  `version/git.properties` names the commit, read through HTTP Range requests of the zip directory without downloading
  the 180 MB jar.
  - This matched the `Resolved version` of all 10 retained Jenkins builds. The one mismatch is a rebuild of the same
    commit. The tightest case, #967, reached start-all 94 seconds after its snapshot was published.
  - 17 deploys came within 4 minutes of a newer snapshot. The closest is 2026-11-17 13:43, 86 seconds after the snapshot
    of 54131d6d6; it is taken to run that commit, which at worst moves one fix by two days.
  - Those 75 deploys of a new commit are backfilled into `deploy` (`dbschema.md`, 2026-12-04).
  - Before that, the deploy is taken to run the newest commit on master with an earlier commit time. Those sections are
    marked approximate and are not backfilled. Master is followed through its first parents except at the merges of
    master into a feature branch that master was then fast-forwarded to - `feature/unified-jobs`,
    `slim-reusable-modules` - where the first parent is the feature branch. Following those put every deploy from
    2026-06-15 to 2026-07-10 on one feature branch commit.
- **Commit triage and the OpenAPI spec:** every commit since v1.0.0 was read for client-visible changes.
  - A section of the changelog lists the commits between two squashed deploys (`git rev-list prev..this`). A commit
    merged late therefore lands in the deploy that first carried it, whatever its commit date.
  - As a cross-check, the OpenAPI spec of each release jar at the triage boundaries (and of the deployed d8ef583) was
    dumped offline with `OpenApiFactory.build` and the server's object mapper, then diffed. Every operation, parameter,
    schema property and enum value the spec gained or lost is covered by an entry, or is deliberately left out
    (admin, internals).

## Rejected
- **Git tags or a GitHub Deployment pushed by the Jenkins prod job:** visible on GitHub, but the freestyle job would
  need GitHub credentials. It would also miss deploys run by hand on the VM.
- **A log file written by `redeploy.sh`:** private, and lost with the VM.
- **GitHub Releases per squashed deploy:** they would give a watchable feed, but they are another thing to keep in sync.
  The changelog is the one place.

## Non-goals
- Storing the OpenAPI spec of every deploy, so that consecutive deploys could be diffed mechanically. A spec is around
  1 MB. It can be dumped from any release or snapshot jar when needed.
- Deploys of dev and test. They record themselves into their own databases, and nobody backfills them.

## Known gaps
- `redeploy.sh nocomponents` never calls start-all, and nor does a deploy whose stop-all of the old app fails. Such a
  deploy goes live unrecorded. #968 on 2026-12-03 was one: its stop-all got a 401, the new app ran without components,
  and #969 replaced it 15 minutes later. Folded into a 24 hour period, it does not matter.
- A rollback to a jar from before this change cannot record itself.
