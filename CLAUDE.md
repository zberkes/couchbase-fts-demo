# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

A demo of driving **Couchbase FTS indexes from inside N1QL** (`SEARCH()`) — text, geo, or
both at once — while `category`/`rating` stay ordinary N1QL predicates backed by GSI.
Couchbase runs in Docker;
a Spring Boot 4.1 / Java 25 app seeds ~20k documents and serves a search API.

The repo root is `/home/zoli/work/vibe/couchbase`; the Gradle project lives in
`couchbase-fts-demo/`. Commit after each completed task.

## Commands

```bash
docker compose up -d                  # server + one-shot idempotent init container
docker compose up couchbase-init      # re-run init alone (safe, reports "already exists")
docker compose down -v                # wipe everything including the data volume

# six nodes, three of them search-only, on static bridge IPs (no published ports, so it
# coexists with the single-node stack). Console: http://172.28.0.11:8091
docker compose -f docker-compose.cluster.yml up -d
docker compose -f docker-compose.cluster.yml down -v

cd couchbase-fts-demo
./gradlew bootRun                     # seeds on startup, then serves :8080
./gradlew compileJava
./gradlew test                        # PlaceSearchIntegrationTest: own Couchbase via
                                      # Testcontainers, 1k documents, ~75s, no prerequisites
./gradlew smokeTest                   # FullDatasetSmokeTest against a running instance and
                                      # its 20k documents, ~5s; aborts if unreachable
./gradlew smokeTest -Pcouchbase.connectionString=couchbase://n1,n2,n3   # another cluster
./gradlew test --tests '*PlaceSearchIntegrationTest.textSearch'   # single test

# see the generated N1QL
./gradlew bootRun --args="--logging.level.zoli.couchbaseftsdemo.search=DEBUG"
```

Web console <http://localhost:8091> (`admin`/`password123`). Query service on 8093, FTS on
8094 — both are reachable with plain curl and are the fastest way to check a hypothesis:

```bash
curl -s -u admin:password123 -X POST http://localhost:8093/query/service \
  --data-urlencode 'statement=SELECT COUNT(*) FROM `demo`.`app`.`documents`'
curl -s -u admin:password123 http://localhost:8094/api/index/places_text_idx/count
```

Requires a **JDK 25**; the toolchain has no auto-provisioning, so the build fails without one.

## Timing expectations

Seeding 20k documents takes ~7 seconds; **FTS then needs ~2 minutes** to index them into all
three indexes. Searches return partial results until `…/api/index/<name>/count` reaches 20000
for all of them — do not conclude a query is broken before checking that. A full `down -v` →
working state cycle is ~5 minutes.

**If a count freezes short of 20000, it is the FTS memory quota, not a bug.** 512 MB is not
enough to build the three indexes at once: the herder gets 2/3 of it, starts throttling, and
the counts stop (measured: stuck at ~17000 indefinitely, the only trace being `indexing over
indexQuota` in `/opt/couchbase/var/lib/couchbase/logs/fts.log`). `docker/init-cluster.sh`
therefore sets `--cluster-fts-ramsize 1024`. Steady state afterwards is ~220 MB, so do not
"optimise" it back down based on the finished size.

**Never judge a missing `SEARCH_SCORE()` from a single run** on any query shape that puts two
FTS scans into an `IntersectScan`: on 7.6.11 the first execution could return rows with no
score at all, with a repeat then returning every score (44/44 missing then 0, another term
23/37 then 0, a third 0 straight away). It did not reproduce on 8.0.2 in 14 fresh shapes, but
a single FTS scan never does it at all, which is why the search service avoids the intersect
entirely (see the combined index below).

## Architecture

`docker/init-cluster.sh` stops at an **empty collection**: cluster, bucket, scope,
collection. Indexes and data are the application's job, so the app can bring any prepared
bucket to a working state on its own.

The app splits into four packages under `zoli.couchbaseftsdemo`:

- `provision` — `CouchbaseProvisioner` (`@Order(0)`) creates missing GSI indexes via
  `CREATE INDEX IF NOT EXISTS` and missing FTS indexes from
  `src/main/resources/couchbase/fts/*.json`, retargeting `sourceName` and the single
  `types` key onto the configured keyspace. **New index → add it here** (a JSON file, or a
  statement in `ensureGsiIndexes`), not to a live cluster, or a fresh clone will lack it.
  GSI names live here as constants and are imported by `PlaceSearchService`.

- `place` — the `Place` entity (`@Document` + `@Scope("app")` + `@Collection("documents")`),
  plus `PlaceGenerator`, which scatters locations ±0.15° around 20 real city centres so geo
  queries cluster meaningfully instead of returning uniform noise.
- `seed` — `PlaceDataSeeder` (`@Order(1)`, after the provisioner because counting documents
  needs an index) tops the collection up to `app.seed.target-count`, skipping when already
  full.
- `search` — `PlaceSearchService` builds one N1QL statement combining the FTS search with the
  N1QL predicates. `buildStatement()` picks one of two shapes and the FTS index to match,
  from which parameters arrived and how the caller wants the results sorted. This is where
  the non-obvious behaviour lives.

Keyspace and index names come from `app.search.*` and are validated against
`[A-Za-z0-9_.\-%]+` at startup, because they are interpolated into the statement rather than
bound as parameters.

**Nothing is pinned to `localhost` or to a fixed name.** The connection string is
`${COUCHBASE_CONNECTION_STRING:couchbase://localhost}`, and `FullDatasetSmokeTest` resolves
the same value through `ClusterUnderTest` (system property -> env var -> local default),
feeding it to Spring via `@DynamicPropertySource`. Its reachability precondition is a plain
TCP connect to the first seed node, not an HTTP call to `:8091`, because a TLS-only managed
cluster answers on a different port behind a certificate. The suite also takes the keyspace
and index names from `SearchProperties` and the expected document count from
`SeedProperties` - do not reintroduce literals there, they are what makes it portable.

`app.provision.fts.index-partitions` / `.num-replicas` override the `planParams` of FTS
indexes **at creation time only**. The JSON files say one partition, no replica, which puts
the whole index on a single search node - correct here, wrong on a cluster where several
nodes run the search service. `PlaceSearchIntegrationTest.ftsPlanParamsAreApplied` asserts the
configured value reaches the server; `docker-compose.cluster.yml` is there to check the rest
by hand. Measured on it: 3 indexes x 3 partitions x 2 copies = 18 pindexes, six per search
node. **Do not describe one replica as high availability** - stopping a search node made
searches fail outright (HTTP 500, index count 20000 -> 13326) until a hard failover promoted
the replicas. See docs/n1ql-fts-queries.md 0b for the full comparison; every query rule
reproduced on the cluster within noise.

## Query-planner constraints (do not "clean these up")

`docs/n1ql-fts-queries.md` is the general guide to this technique — rules, security
boundary, verification method, symptom→cause table. Read it before changing how the
statement is built, and update it if you learn something new about the planner.

`PlaceSearchService` looks inconsistent on purpose. Each of these was measured on this
dataset; the comments in the file record the numbers, and README.md explains them in full.

- **The geo query object is inlined, not parameterised.** The planner inspects it at plan
  time to decide the geo index applies; as a parameter it falls back to `PrimaryScan3` over
  the whole collection and no `USE INDEX` hint overrides that (820ms → 7ms). Safe only
  because lat/lon are range-checked finite doubles and `distance` is regex-validated.
- **The text query stays a bound parameter.** It is arbitrary user input and must never
  reach the statement text; it is pushed down correctly anyway.
- **`LIMIT`/`OFFSET` are integer literals.** A parameterised `LIMIT` is not pushed into the
  FTS scan, so every match gets fetched and sorted before the tail is discarded
  (355ms → 20ms).
- **`USE INDEX (... USING FTS)` is added when a text search is present.** Otherwise the GSI
  joins the `IntersectScan` and `SEARCH_SCORE()` comes back MISSING for the rows it
  contributed (12-50 of 50 across five queries), silently breaking `sort=score`. Queries with no
  text search are deliberately left unhinted so they can still use the GSI.
- **`idx_places_rating` exists because `rating` is the second column** of
  `idx_places_category_rating` and so has no usable prefix on its own (183ms → 7ms).
- **`q` + `lat`/`lon` never emits two `SEARCH()` calls.** Two searches on the same alias force
  an `IntersectScan`, after which the planner re-checks both `search()` predicates in a
  `Filter` below the `Fetch` — rebuilding every surviving document in memory per index
  mapping. Cost tracks the intersection size, not the hit count (5/21/46/167 rows →
  45/381/492/2689ms). A `LIMIT` below the intersection size is pushed down on 8.0.2, but the
  `ORDER BY` this service always emits brings the full cost back. Restoring that shape is the
  single most expensive change you can make here. Instead, `usesKeyIntersect()` picks between
  two shapes:
  - `sort=score` (the default) → one `SEARCH()` with a `conjuncts` query against
    `places_combined_idx`: 494ms → **28ms**, scores intact.
  - `sort=rating`/`name` → `WITH` id subqueries + `USE KEYS ARRAY_INTERSECT`: **13ms**, no
    third index needed, but `score` is `null` because the search sits in a subquery.
  Both return the same documents; the tests assert that.
- **`explain=true` also reads `WITH` bindings.** A `USE KEYS` statement plans as a bare
  `KeyScan`; the subqueries live in `~children[0].bindings[].expr` as compiled text, not as
  operators, so `collectWithBindings()` pulls the index names out and reports them as
  `SubquerySearch(<index>)`. Without that the plan would under-report and the
  expectedIndexes-vs-plan assertions would be meaningless on that path.

Two `SEARCH()` calls on the same keyspace would each need their own `out` name — the reason
`TEXT_OUT`/`GEO_OUT` exist; they now double as the CTE names on the key-intersect path.

`expectedIndexes` in the response is derived from the predicates, not measured. If you change
the predicate/index mapping, re-check it against reality with `explain=true`, which returns
the scan operators the query service actually chose.

## Verifying changes

`./gradlew test` is self-contained and is the first thing to run; `smokeTest` adds the
assertions that only the full 20k set can make (per-city geo isolation, plan-vs-claim for
every filter combination). Both assert on `explain=true` output, so a change that quietly
stops using an index fails the build rather than just getting slower.

Watch the dataset size in `PlaceSearchIntegrationTest`: 20 cities × 20 categories divides
a small corpus fast, and an over-narrow filter combination silently returns zero rows,
which reads as a failure of whatever the test meant to prove.

For ad-hoc checks against the running app:

```bash
curl -s 'localhost:8080/api/places/search?minRating=4.5&explain=true' | jq '.expectedIndexes, .plan'
```

A geo sanity check that catches indexing mistakes: a 20km radius around a city anchor must
return only that city's documents, and shrinking the radius must produce a smooth gradient
(1/5/10/20km around Budapest ≈ 4/106/432/1010).
