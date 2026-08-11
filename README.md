# Couchbase FTS + N1QL demo

A local Couchbase Server (Docker) plus a Spring Boot client that seeds ~20k documents
and exposes a search API which drives **FTS from inside N1QL** via the `SEARCH()` function —
full text, geo radius, or both in one search — while filtering on `category` / `rating` with
plain N1QL.

```
.
├── docker-compose.yml          couchbase server + one-shot init container
├── docker/init-cluster.sh      cluster + bucket + scope/collection only (idempotent)
├── .env                        credentials + bucket/scope/collection names (gitignored)
└── couchbase-fts-demo/         Spring Boot 4.1 app (Java 25, Gradle Kotlin DSL)
    └── src/main/resources/couchbase/fts/
        ├── places_text_idx.json      FTS index over the text fields
        ├── places_geo_idx.json       FTS index over the geopoint
        └── places_combined_idx.json  both, for queries that use text and geo at once
```

The split is deliberate: the script only gets the cluster as far as an **empty
collection**. Indexes and data belong to the application, so pointing the app at any
prepared bucket brings it to a working state.

## Tests

```bash
cd couchbase-fts-demo
./gradlew test        # self-contained: starts its own Couchbase, seeds 1k docs, ~75s
./gradlew smokeTest   # against a running instance and its 20k docs, ~5s
```

`smokeTest` defaults to the local cluster but takes any other — see
[Configuration](#pointing-the-smoke-test-at-another-cluster).

`PlaceSearchIntegrationTest` needs nothing but Docker — Testcontainers hands the app a bare
bucket, so it also covers the provisioner building the scope, collection and every index
from scratch. `FullDatasetSmokeTest` is excluded from `test` and asserts what only the full
dataset shows: per-city geo isolation, and that every filter combination goes through the
index the API claims. It aborts rather than fails when the cluster is unreachable.

Both suites assert on the `explain=true` plan, so a change that silently stops using an
index breaks the build instead of merely getting slower.

## Requirements

Docker, and a **JDK 25** installation — the Gradle toolchain requires it and
auto-provisioning is not configured, so the build fails outright without one.

## Quick start

```bash
docker compose up -d          # server + init; init exits 0 when done
cd couchbase-fts-demo && ./gradlew bootRun
```

On startup the app creates any missing GSI and FTS index (`CouchbaseProvisioner`) and
then tops the collection up to `app.seed.target-count` (20 000) documents
(`PlaceDataSeeder`). Both are idempotent: from an empty bucket the first run takes ~20 s,
a restart ~0.2 s. Turn either off with `app.provision.enabled` / `app.seed.enabled`.

Web console: <http://localhost:8091> (`admin` / `password123`).

**FTS indexing of the 20k documents takes ~2 more minutes after seeding returns**, across
all three indexes. Until it finishes, searches return partial results. Check
`curl -u admin:password123 localhost:8094/api/index/places_text_idx/count` (and
`places_geo_idx`, `places_combined_idx`) before concluding anything is wrong.

If a count stops climbing and stays there, the FTS memory quota is too small — see
`docker/init-cluster.sh`, which sets 1024 MB for exactly this reason.

## Data model

`Place` (`demo`.`app`.`documents`), ~5.3 KB per document:

| field | type | used for |
| --- | --- | --- |
| `name`, `category`, `description` | text | full text search |
| `tags` | string array | full text search (keyword analyzer) |
| `address` | `{street, city, region, postalCode, country}` | full text search |
| `reviews[]` | `{author, rating, comment}` | full text search |
| `location` | `{lon, lat}` | **FTS geopoint** |
| `attributes` | freeform nested map, ≤3 levels, string leaves, keys not fixed | full text search, field-scoped via `POST /api/places/search`; plain `q` on GET only if `includeAttributes=true`, see note 7 |
| `rating`, `reviewCount`, `phone`, `website`, `createdAt` | scalars | N1QL filters |

Locations are scattered ±0.15° around 20 real city centres, so geo queries return
meaningful clusters rather than uniform noise.

## Indexes

| index | type | contents |
| --- | --- | --- |
| `places_text_idx` | FTS | name, category, description, tags, address.\*, reviews.\* — all `include_in_all`, so an unqualified query searches every field — **plus** `attributes.*` via a dynamic sub-mapping, field-scoped only, see note 7 |
| `places_geo_idx` | FTS | `location` as `geopoint` |
| `places_combined_idx` | FTS | the text fields, `location`, **and** `attributes.*` — used when `q` and `lat`/`lon` arrive together, see note 5 |
| `idx_places_category_rating` | GSI | `(category, rating)` |
| `idx_places_rating` | GSI | `(rating)` — see note 4 |
| `#primary` | GSI | primary |

## REST API

### `GET /api/places/search`

| param | default | notes |
| --- | --- | --- |
| `q` | – | free text; runs against `places_text_idx` |
| `matchAll` | `false` | `true` = all terms must match (AND); only affects `queryType=match` |
| `includeAttributes` | `false` | `true` = `q` also searches inside `attributes.*` (via the FTS `_all` default field, which a dynamic mapping can't opt out of, see note 7); `false` keeps the default field list |
| `queryType` | `match` | `match` \| `match_phrase` \| `term` \| `prefix` \| `wildcard` \| `regexp` \| `fuzzy` — see note 8. `term`/`prefix`/`wildcard`/`regexp` compare against raw (lower-cased) indexed terms, not analyzed text |
| `category` | – | exact match, N1QL |
| `minRating`, `maxRating` | – | range, N1QL |
| `lat`, `lon` | – | must be given together; runs against `places_geo_idx`, or `places_combined_idx` when `q` is also given |
| `distance` | `10km` | `mm cm in yd ft m km mi`, e.g. `500m`, `2.5km` |
| `sort` | `score` | `score` \| `rating` \| `name`; falls back to `rating` without `q`. With `q` **and** `lat`/`lon` this also picks the query shape — see note 6 |
| `limit` | `20` | capped at 100 |
| `offset` | `0` | |
| `explain` | `false` | also run `EXPLAIN` and return the scan operators actually chosen |

Returns `count`, `limit`, `offset`, `tookMillis`, `expectedIndexes`, `results[]`, and
`plan` when `explain=true`. `score` is populated when `q` was given, except on the id-intersect
path of note 6. Bulky fields (`description`, `reviews`) are omitted from search results.

`expectedIndexes` is derived from the predicates, not measured — it has been checked
against `plan` for every filter combination, but `explain=true` is the ground truth:

```bash
curl 'localhost:8080/api/places/search?minRating=4.5&explain=true' | jq '.expectedIndexes, .plan'
# ["idx_places_rating"]
# ["IndexScan3(idx_places_rating)"]
```

### `GET /api/places/{id}`

The full stored document, `404` if unknown.

### `POST /api/places/search`

Field-scoped search: one or more independent `{field, query, queryType}` triples, each
matched against its own exact FTS field path with its own comparison mode, ANDed together.
This is the way to search inside `attributes.*` without `includeAttributes=true` on the GET
endpoint (plain `q` there never does unless that flag is set, see note 7) — but any mapped
text field (existing or under `attributes.*`) can be named. `queryType` is optional per
entry, defaults to `match`, and accepts the same seven values as the GET endpoint's
`queryType` (note 8). No `lat`/`lon` here; everything else (`category`, `minRating`,
`maxRating`, `sort`, `limit`, `offset`, `explain`) works the same as the GET endpoint.

```json
{
  "fieldQueries": [
    { "field": "attributes.amenities.wifi", "query": "free" },
    { "field": "attributes.amenities.parking.type", "query": "gar", "queryType": "prefix" },
    { "field": "description", "query": "sea view" }
  ],
  "minRating": 4,
  "sort": "score",
  "explain": true
}
```

```bash
curl -s -X POST localhost:8080/api/places/search -H 'Content-Type: application/json' -d '
  {"fieldQueries":[{"field":"attributes.amenities.wifi","query":"free"}]}'
```

Returns the same `SearchResponse` shape as the GET endpoint, with `attributes` populated
on each hit.

### Examples

```bash
# free text across every indexed field except attributes.* — see note 7
curl 'localhost:8080/api/places/search?q=bakery%20coffee&limit=5'

# everything at once: text (FTS) + radius (FTS) + category & rating (N1QL)
curl 'localhost:8080/api/places/search?q=market&lat=47.4979&lon=19.0402&distance=30km&category=Farmers%20Market&minRating=3.5'

# no search at all -> served by the GSI
curl 'localhost:8080/api/places/search?category=Museum&minRating=4.5&sort=rating'
```

## Query-planner notes

The rules below are specific to this codebase. For the general technique — how to combine
`SEARCH()` with N1QL predicates, what to validate, how to read a plan, and a review
checklist — see **[docs/n1ql-fts-queries.md](docs/n1ql-fts-queries.md)**.

Eight non-obvious things (six measured on **Couchbase 8.0.2**, and first found on 7.6.11 —
[docs/n1ql-fts-queries.md §0](docs/n1ql-fts-queries.md) lists the two details that moved
between the versions; notes 7 and 8 are newer and not yet re-measured after the later
downgrade to 8.0.0 running here — see the version note at the top of that doc). All but the
fourth are handled in `PlaceSearchService` and each is easy to reintroduce by "tidying up"
the code.

**1. A parameterised geo query silently disables the geo index.** The planner reads the
FTS query object at plan time to decide whether the geo index applies. Passed as a named
parameter it cannot, so it falls back to `PrimaryScan3` over all 20k documents — and no
`USE INDEX` hint overrides that. Inlining the geo query object took a 2 km search from
**820 ms to 7 ms**. It is inlined from range-checked finite doubles and a regex-validated
distance, so nothing user-controlled reaches the statement text. The *text* query stays a
bound parameter: it is arbitrary user input, and it gets pushed down correctly anyway.

**2. A parameterised `LIMIT` is never pushed into the FTS scan.** The search service then
returns every match and the query service fetches and sorts all of them before throwing
the tail away: **355 ms vs 20 ms** for a 978-hit term. `LIMIT`/`OFFSET` are therefore
emitted as validated integer literals.

**3. Letting the GSI join the intersect loses `SEARCH_SCORE()`.** With a text search plus
`category` and `rating` filters the planner builds an `IntersectScan` over the FTS index
*and* `idx_places_category_rating`, and rows contributed by the GSI come back with `score`
MISSING — **12 to 50 of 50 rows** across five queries on 8.0.2 (48 of 50 on 7.6.11), which
quietly breaks `sort=score`. It is not stable enough to predict: the same query returned 50
missing three times and 40 the fourth.
Pinning the scan with `USE INDEX (... USING FTS)` when a text search is present restores
full score coverage; category/rating become post-filters. Queries *without* a text search
are deliberately left unhinted so they can still use the GSI.

The hint fixes the GSI case completely — a **single** FTS scan scores every row, whatever
N1QL filters are stacked on top. What it cannot fix is a **second** FTS scan in the
intersect; that is note 5.

**4. `rating` alone could not use the composite index.** `idx_places_category_rating` is
`(category, rating)`, so a rating-only filter has no usable prefix and the planner went
to `PrimaryScan3` over all 20k documents — **183 ms**, against 3–5 ms once a `category`
predicate let it use the composite index. That is what `idx_places_rating` is for: the
same filter is now **7 ms**. (Re-verified on 8.0.2 by dropping the index and reading the
plan, not by assuming.) Adding it did not perturb the other plans; `category` and
`category + rating` still take the composite index.

**5. Two `SEARCH()` calls on one keyspace cost an order of magnitude.** `q` plus `lat`/`lon`
used to emit two `SEARCH()` calls against the two FTS indexes. That forces an
`IntersectScan`, and the planner then re-checks *both* `search()` predicates in a `Filter`
after the `Fetch` — which means rebuilding each surviving document in memory per index
mapping. The cost tracks the size of the intersection, not the number of hits (5 rows 45 ms,
21 rows 381 ms, 46 rows 492 ms, 167 rows 2.7 s). A *single* FTS scan never pays this — the
`Filter` still names the `search()` but the check is skipped, so 978 fetched rows cost
349 ms, i.e. 0.36 ms each. On 8.0.2 a `LIMIT` below the intersection size does get pushed
into the scan (`limit=1` 7 ms, `limit=20` 16 ms), but any `ORDER BY` — which this API always
emits — brings the full 478 ms back, so it does not rescue the shape.

`places_combined_idx` holds the text fields **and** the geopoint, so that case is now one
`SEARCH()` with a `conjuncts` query: **494 ms → 28 ms**, same results. The geo conjunct is
still inlined (note 1) while `$ftsText` stays a bound parameter inside the inlined object —
the planner only needs to see the geo half to pick the index. The old two-scan path also lost
`SEARCH_SCORE()` non-deterministically on the first execution of a query shape on 7.6.11
(44 of 44 missing then 0; another term 23 of 37 then 0; a third 0 straight away). That did
not reproduce on 8.0.2 in 14 fresh shapes — but with a single scan it cannot happen at all,
so `sort=score` is reliable on every path regardless of version.

**6. Without a score, intersecting id lists beats searching at all.** `sort=rating` or
`sort=name` with `q` *and* `lat`/`lon` does not search the combined index. It puts each
`SEARCH()` alone in a `WITH` subquery that returns only `META().id`, intersects the two lists
with `ARRAY_INTERSECT`, and reads the survivors by key:

```sql
WITH txt AS (SELECT RAW META(t).id FROM … WHERE SEARCH(t, $ftsText, {"index":"places_text_idx"})),
     geo AS (SELECT RAW META(g).id FROM … WHERE SEARCH(g, {…30km…}, {"index":"places_geo_idx"}))
SELECT … FROM `demo`.`app`.`documents` AS p USE KEYS ARRAY_INTERSECT(txt, geo)
WHERE p.category = $category AND p.rating >= $minRating ORDER BY p.rating DESC LIMIT 20
```

Same 45 documents, **13 ms** — and no third index is involved. Each subquery is *covered*
(`cover(search(…))` in the plan), so producing 978 and 1006 ids costs ~5 ms each and touches
no documents; only the intersection is fetched. It holds up as the sets grow — 147-row
intersection: 16 ms against 2626 ms for the two-`SEARCH()` version.

What it costs is the score: the search lives in a subquery, so `SEARCH_SCORE()` has nothing
to refer to and `score` comes back `null`. That is why `sort=score` — the default — stays on
the combined index. `category`/`rating` deliberately remain ordinary predicates rather than a
third intersected id list: that is a wash when the predicate is selective (`category`, 72 ms
vs 73 ms on a 978-row intersection) and loses when it is not (`rating >= 3.5`, 7816 ids,
26 ms vs 14 ms).

**7. A dynamically-mapped field can't opt out of `_all`.** `attributes` has to be indexed
dynamically — its keys are not fixed in advance, so the mapping cannot enumerate them the
way every other field is enumerated (§4 of docs/n1ql-fts-queries.md). But Couchbase
FTS/bleve gives a dynamically detected field no `include_in_all` override: it always
defaults to `true`, so once `attributes` is mapped in `places_text_idx`, plain `q`
(unqualified, i.e. against `_all`) would start matching inside it too. Fixed by having
`textQuery()` search a named `disjuncts` list of the known non-attribute fields instead of
relying on the implicit `_all` default — see `PlaceSearchService.TEXT_SEARCH_FIELDS`. That
also changes what `matchAll=true` means: it used to require all query terms *somewhere* in
the shared `_all` bag (possibly different original fields); now it requires all terms
*within one field*, since each `disjuncts` clause is matched independently. There is no
allowlist restriction on the field-scoped `POST /api/places/search` endpoint (any mapped
field, including `attributes.*`, can be targeted by name) — the `_all` shortcut is the only
thing that had to be narrowed, and it is still reachable on purpose via `includeAttributes=true`
(`textQuery()` then queries the bare `_all` default field instead of the `disjuncts` list,
since `attributes.*` has no single fixed name to add to that list but is always in `_all`
regardless).

**8. Seven comparison modes, only two of them analyzed.** `queryType` (GET) and each field
query's `queryType` (POST) select the bleve/FTS query kind: `match`/`match_phrase` run the
field's `standard` analyzer over the query text — same as at index time, so case and
tokenization match automatically. `term`/`prefix`/`wildcard`/`regexp`/`fuzzy` compare
directly against the *raw stored terms*, bypassing the analyzer entirely — `fuzzy` included:
despite reading like a `match` variant, bleve's fuzzy query is a term query with an
edit-distance bound, enumerating raw indexed terms via a Levenshtein automaton, not an
analyzed one. Since the standard analyzer lower-cases everything at index time, a
`queryType=term` query for `"Free"` will not match a document whose
`attributes.amenities.wifi` was indexed from `"free"` — the caller has to lower-case first.
This is genuine Couchbase FTS behaviour, not a bug this demo works around (see
docs/n1ql-fts-queries.md §4b). `matchAll` only has an effect under `queryType=match`: the
other six modes have no multi-token "operator" to combine.

**`queryType=fuzzy` currently returns zero rows on Couchbase 8.0.0** whenever the statement
needs a `Fetch` — i.e. whenever any field beyond `META().id`/`SEARCH_SCORE()` is projected,
which this API always does. Measured directly: `IndexFtsSearch` alone (covered, `id` + score
only) finds and scores the matches correctly; add a `Fetch` for `p.name` and the row count
drops to 0 — for the *same* ids, which fetch normally with a separate `USE KEYS` query. Every
other query kind (`match`, `match_phrase`, `term`, `prefix`, `wildcard`, `regexp`) works
correctly through the same `Fetch`. This looks like a genuine server-side issue specific to
`fuzzy` + `Fetch`, not application code — see docs/n1ql-fts-queries.md §4c for the full
isolation and the version caveat (this has not been checked against 8.0.2, only 8.0.0).

### Rough timings (Couchbase 8.0.2, 20k docs, `limit=50`, warm)

| query | time |
| --- | --- |
| `category` (+ `rating`) | ~4 ms |
| geo 2 km | ~5 ms |
| `rating` only | ~7 ms |
| text + geo (+ filters), `sort=rating` — id intersect | ~13 ms |
| text only | ~16 ms |
| text + geo (+ filters), `sort=score` — combined index | ~28 ms |
| geo 25 km (~1000 matches) | ~130 ms |
| no filters at all (primary scan + sort) | ~180 ms |
| text + `category` + `rating` | ~346 ms |
| ~~text + geo, two intersecting indexes~~ | ~~~494 ms~~ (see note 5) |

The slower rows are inherent to this split: once N1QL post-filters an FTS result set, the
`LIMIT` can no longer be pushed into the scan, so the engine fetches the matches it needs
to filter. Moving `category`/`rating` into the FTS index would make a single `SEARCH()`
handle everything and push the limit down — at the cost of the N1QL-side filtering this
demo is meant to show.

## Configuration

`.env` drives Docker (gitignored — `docker-compose.yml` falls back to the same values, so
a fresh clone works without it; copy `.env.example` to override).
`couchbase-fts-demo/src/main/resources/application.yaml` drives the app
(`spring.couchbase.*`, `spring.data.couchbase.*`, `app.provision.*`, `app.seed.*`,
`app.search.*`). The keyspace and index names in `app.search` are interpolated into the
statement and are validated against `[A-Za-z0-9_.\-%]+` at startup. The FTS definitions
are authored against one keyspace and retargeted to the configured bucket/scope/collection
when they are created.

Nothing is pinned to `localhost`. Every value that changes between environments has an
environment variable:

| variable | default | notes |
| --- | --- | --- |
| `COUCHBASE_CONNECTION_STRING` | `couchbase://localhost` | comma-separated seed nodes; `couchbases://` for TLS |
| `COUCHBASE_ADMINISTRATOR_USERNAME` / `_PASSWORD` | `admin` / `password123` | |
| `COUCHBASE_BUCKET` / `_SCOPE` / `_COLLECTION` | `demo` / `app` / `documents` | |
| `COUCHBASE_FTS_INDEX_PARTITIONS` | *(the JSON files' value: 1)* | see below |
| `COUCHBASE_FTS_NUM_REPLICAS` | *(the JSON files' value: 0)* | |

```bash
COUCHBASE_CONNECTION_STRING=couchbase://node1,node2,node3 ./gradlew bootRun
COUCHBASE_CONNECTION_STRING=couchbases://cb.example.com \
  COUCHBASE_ADMINISTRATOR_USERNAME=svc COUCHBASE_ADMINISTRATOR_PASSWORD=... ./gradlew bootRun
```

Seed nodes do not have to run the search service — the SDK discovers the cluster topology
and routes search and query work to the nodes that do.

### Clusters where only some nodes run FTS

The index definitions in `couchbase/fts/*.json` carry `indexPartitions: 1`, which is right
for a single-node dev cluster and wrong everywhere else: **one partition means the whole
index is built and served by one search node**, however many the cluster has. The others
stay idle, and losing that node loses the index until it is rebuilt.

`app.provision.fts.index-partitions` and `.num-replicas` override the `planParams` of every
index this app creates. Set partitions to at least the number of search nodes, and one
replica for availability:

```bash
COUCHBASE_FTS_INDEX_PARTITIONS=3 COUCHBASE_FTS_NUM_REPLICAS=1 ./gradlew bootRun
```

Both cost memory on the search nodes — and FTS is memory-hungry while building (see the
note above about the quota). Left unset, the JSON values apply, so the local setup is
unchanged.

Measured on the six-node cluster below: 3 indexes × 3 partitions × 2 copies = 18 pindexes,
evenly spread six per search node. One caveat worth knowing before relying on the replica —
stopping a search node made searches **fail** (HTTP 500) rather than degrade, and the index
count dropped to 13 326 of 20 000; a `couchbase-cli failover --hard` promoted the replicas
and restored both within seconds. A replica is recoverability, not a seamless failover.

### A local multi-node cluster

`docker-compose.cluster.yml` starts six nodes on static bridge IPs — three data/index/query,
three search-only — so the placement claims above can be checked rather than assumed. It
publishes no ports and does not collide with the single-node stack; both can run at once.

```bash
docker compose -f docker-compose.cluster.yml up -d       # ~2 min incl. rebalance
COUCHBASE_CONNECTION_STRING=couchbase://172.28.0.11,172.28.0.12,172.28.0.13 \
  COUCHBASE_FTS_INDEX_PARTITIONS=3 COUCHBASE_FTS_NUM_REPLICAS=1 \
  ./gradlew bootRun --args="--server.port=8090"
./gradlew smokeTest -Pcouchbase.connectionString=couchbase://172.28.0.11,172.28.0.12,172.28.0.13
docker compose -f docker-compose.cluster.yml down -v
```

Console on <http://172.28.0.11:8091>. Host-to-container IPs work on Linux; elsewhere the
nodes need published ports and alternate-address configuration.

The override is applied **at creation only**. Repartitioning an existing index rebuilds it
from scratch, which is not a decision a startup hook should make on its own; change it in
the console, or drop the index and restart.

### Pointing the smoke test at another cluster

```bash
./gradlew smokeTest                                                    # couchbase://localhost
./gradlew smokeTest -Pcouchbase.connectionString=couchbase://n1,n2,n3
COUCHBASE_CONNECTION_STRING=couchbases://cb.example.com ./gradlew smokeTest
```

`-Pcouchbase.username` / `-Pcouchbase.password` exist too, but prefer the environment
variables for real credentials — a `-P` value lands in the process list. The suite reads
the keyspace, the index names and the expected document count from the same configuration
the app uses, so there is nothing else to line up. It aborts (does not fail) when the
cluster is unreachable.

To watch the generated N1QL:

```bash
./gradlew bootRun --args="--logging.level.zoli.couchbaseftsdemo.search=DEBUG"
```
