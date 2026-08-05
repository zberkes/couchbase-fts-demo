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
./gradlew smokeTest   # against the running instance and its 20k docs, ~5s
```

`PlaceSearchIntegrationTest` needs nothing but Docker — Testcontainers hands the app a bare
bucket, so it also covers the provisioner building the scope, collection and every index
from scratch. `FullDatasetSmokeTest` is excluded from `test` and asserts what only the full
dataset shows: per-city geo isolation, and that every filter combination goes through the
index the API claims. It aborts rather than fails when nothing is listening on :8091.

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
| `rating`, `reviewCount`, `phone`, `website`, `createdAt` | scalars | N1QL filters |

Locations are scattered ±0.15° around 20 real city centres, so geo queries return
meaningful clusters rather than uniform noise.

## Indexes

| index | type | contents |
| --- | --- | --- |
| `places_text_idx` | FTS | name, category, description, tags, address.\*, reviews.\* — all `include_in_all`, so an unqualified query searches every field |
| `places_geo_idx` | FTS | `location` as `geopoint` |
| `places_combined_idx` | FTS | the text fields **and** `location` — used when `q` and `lat`/`lon` arrive together, see note 5 |
| `idx_places_category_rating` | GSI | `(category, rating)` |
| `idx_places_rating` | GSI | `(rating)` — see note 4 |
| `#primary` | GSI | primary |

## REST API

### `GET /api/places/search`

| param | default | notes |
| --- | --- | --- |
| `q` | – | free text; runs against `places_text_idx` |
| `matchAll` | `false` | `true` = all terms must match (AND) |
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

### Examples

```bash
# free text across every indexed field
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

Six non-obvious things, all measured on this dataset on **Couchbase 8.0.2** (and first
found on 7.6.11 — [docs/n1ql-fts-queries.md §0](docs/n1ql-fts-queries.md) lists the two
details that moved between the versions). All but the fourth are handled in
`PlaceSearchService` and each is easy to reintroduce by "tidying up" the code.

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

To watch the generated N1QL:

```bash
./gradlew bootRun --args="--logging.level.zoli.couchbaseftsdemo.search=DEBUG"
```
