# Combining FTS and N1QL in one Couchbase query

A working guide to driving Couchbase Full Text Search from inside SQL++ (N1QL) with
`SEARCH()`, while keeping ordinary predicates on GSI. Written for a developer picking this
up cold, and structured so it can prime an AI agent during spec-driven development.

**Provenance.** Every number and behaviour below was measured on Couchbase Server **8.0.2**
Enterprise (Docker) with Java SDK 3.11.3 and Spring Boot 4.1, on a single node and then
re-run on a six-node cluster with the search service on three of them (§0b), against a
collection of 20 000 JSON documents averaging ~5.3 KB. The same suite was first run on
7.6.11; §0 lists what changed between the two, which is also the best evidence for how much
of this is version-specific. Behaviour that depends on the query planner is version- and
statistics-sensitive: treat the *rules* as durable and the *numbers* as illustrative, and
re-verify with `EXPLAIN` on your own data. §8 says how.

**Version note.** The docker-compose files and the Testcontainers test now pin
**8.0.0** (downgraded from 8.0.2 to match another environment), not yet re-measured. 8.0.0
is an earlier patch of the same major/minor as everything below, so the rules almost
certainly still hold, but none of the numbers or the §0 7.6.11-vs-8.0.2 comparison have been
re-run on it — re-verify with `EXPLAIN` before trusting anything version-sensitive here.

## 0. What changed between 7.6.11 and 8.0.2

Every rule below was re-measured on 8.0.2 after being established on 7.6.11. **All seven
rules still hold.** Two details moved, both inside Rule 4:

| | 7.6.11 | 8.0.2 |
| --- | --- | --- |
| `LIMIT` on a two-`SEARCH()` `IntersectScan` | not pushed down — `LIMIT 1` cost the same as `LIMIT 20` (both ~510 ms) | pushed down while the limit stays *below* the intersection size: `LIMIT 1` 7 ms, `LIMIT 20` 16 ms, `LIMIT 45` (= all matches) 481 ms |
| `SEARCH_SCORE()` missing on the first execution of a two-scan shape | reproduced on 2 of 3 fresh query shapes (44/44 and 23/37 rows) | **did not reproduce** in 14 fresh shapes — every row scored on the first run |

The `LIMIT` change is smaller than it looks: any `ORDER BY`, and any `COUNT(*)`, still forces
the whole intersection (478 ms and 481 ms measured), and a real query almost always sorts.
Rule 4's advice is unchanged.

Everything else reproduced within noise, including the two behaviours that cost the most to
find: a parameterised geo query still falls back to `PrimaryScan3` (818 ms vs 7 ms), and the
GSI joining an `IntersectScan` still strips `SEARCH_SCORE()` from most rows (12–50 of 50
across five queries).

## 0b. What a multi-node cluster changes

The rules were established on a single node, so they were re-run on a **six-node cluster**:
three nodes running data + index + query, three running **only** search, one bucket replica,
and every FTS index at three partitions with one replica (18 pindexes, evenly spread six per
search node). `docker-compose.cluster.yml` builds it.

**Nothing about the rules changed.** Every measurement landed within noise of the single-node
numbers, including the ones that matter most:

| | single node | 6 nodes, FTS on 3 |
| --- | --- | --- |
| parameterised geo query (Rule 1) | 820 ms → `PrimaryScan3` | 836 ms → `PrimaryScan3` |
| inlined geo query | 7 ms | 18 ms |
| parameterised `LIMIT` (Rule 2) | 362 ms | 367 ms |
| GSI in the intersect, no hint (Rule 3) | 12–50 of 50 rows unscored | **50 of 50 unscored**, 8 runs |
| two `SEARCH()`, 30 km (Rule 4) | 492 ms | 363 ms |
| two `SEARCH()`, 500 km | 2626 ms | 2730 ms |
| combined index, one `SEARCH()` | 28 ms | 33 ms |
| `USE KEYS ARRAY_INTERSECT` (Rule 5) | 13 ms | 12 ms |
| `rating` only via its own index (Rule 6) | 7 ms | 7 ms |

So the per-document re-check of Rule 4 is not a single-node artefact, and distributing the
index over three nodes does not dilute it — the work is per surviving document, wherever the
partitions live.

**What partitions and replicas actually buy.** Verified by stopping one search node:

| | result |
| --- | --- |
| 3 search nodes up | searches answer in ~20 ms, index count 20000 |
| one node stopped, **no failover** | **searches fail** (HTTP 500); index count drops to 13326, i.e. the partitions on the dead node are simply missing |
| after `couchbase-cli failover --hard` | searches answer again in ~20 ms, count back to 20000, replicas promoted (6 pindexes on each surviving node) |

So `numReplicas: 1` buys **recoverability**, not transparent availability: until the node is
failed over, queries against that index fail rather than returning partial results. Whether
that window is seconds or minutes is a cluster setting, not an index setting — the default
auto-failover timeout is 120 s with `maxCount: 1`. Plan for the gap, and do not read "one
replica" as "no outage".

---

## 1. When to use which index

| Predicate | Belongs to | Why |
| --- | --- | --- |
| free text, relevance ranking, fuzzy/wildcard | **FTS** | GSI has no scoring or analysis |
| geo radius / bounding box / polygon | **FTS** | GSI cannot express spatial containment |
| equality and range on scalars (`category`, `rating`, dates) | **GSI** | far cheaper; single-digit ms |
| existence / array containment | either | measure both |

The reason to combine rather than choose: FTS returns *which documents match*, N1QL does the
joining, projecting, sorting and paging, and GSI narrows the scalar dimensions. You get one
round trip and one result shape instead of doing the intersection in application code.

The reason **not** to combine: once N1QL post-filters an FTS result set, the `LIMIT` can no
longer be pushed into the search — see Rule 2 and §6. If a query is dominated by scalar
filters and only lightly textual, indexing those scalars into the FTS index and doing it all
in one `SEARCH()` is usually faster.

Where two FTS predicates apply at once (text *and* geo, say), the choice is not "two indexes
or one" but "one scan or two". Two `SEARCH()` calls in one query block are an order of
magnitude slower (Rule 4); pick one of:

| you need | do this |
| --- | --- |
| relevance ranking | one index holding both field kinds, one `SEARCH()` with `conjuncts` (Rule 4) |
| no score, sort on a stored field | `WITH` id subqueries + `USE KEYS ARRAY_INTERSECT` (Rule 5) — no new index |

## 2. Anatomy of the statement

```sql
SELECT META(p).id AS id, p.name, p.rating,
       SEARCH_SCORE(p.txt) AS score              -- (5)
FROM   `bucket`.`scope`.`collection` AS p
       USE INDEX (places_combined_idx USING FTS) -- (4)
WHERE  SEARCH(p, {"conjuncts": [                 -- (1) one search, not two (Rule 4)
                    $ftsText,                    --     bound parameter
                    {"location": {"lon": 19.04, "lat": 47.49},
                     "distance": "25km", "field": "location"}  -- inline literal (Rule 1)
                  ]},
              {"index": "places_combined_idx", "out": "txt"})  -- (2)
       AND p.category = $category                -- (3) ordinary predicate
ORDER BY SEARCH_SCORE(p.txt) DESC
LIMIT 50 OFFSET 0                                -- (6) literals
```

1. **Query argument** — a query object, a query string, or a full search request. Combine
   several conditions with `conjuncts`/`disjuncts` inside *one* `SEARCH()`; a second
   `SEARCH()` on the same alias is what Rule 4 is about.
2. **Options** — `index` names the FTS index; `out` names this search's results (§7).
3. Scalar predicates are plain SQL++ and are eligible for GSI.
4. An index hint, needed for a reason that is not obvious (Rule 3).
5. `SEARCH_SCORE(alias.outname)` is the relevance of that particular search.
6. Literals, not parameters (Rule 2).

Two `SEARCH()` calls against two indexes are legal and sometimes unavoidable (different
keyspaces, an index you do not control). Read Rule 4 before choosing that shape.

## 3. The rules

Numbered so a spec or review checklist can cite them.

### Rule 1 — Inline the geo query object; bind the text one

A geo `SEARCH()` whose query object arrives as a **named parameter does not use the geo
index at all**. The planner reads the query object at plan time to decide the index applies;
given a parameter it cannot, and silently falls back to `PrimaryScan3` over the entire
collection. `USE INDEX (… USING FTS)` does **not** override this.

```
parameterised geo query  →  PrimaryScan3(#primary)   818 ms   (7.6.11: 777 ms)
inlined geo query        →  IndexFtsSearch(geo_idx)    7 ms   (7.6.11:   6 ms)
```

There is no error, no warning — only a query that got 120× slower and will get worse as the
collection grows. **This is the single most expensive mistake in this area.**

A text `SEARCH()` does not have this problem: bound as a parameter it still resolves to
`IndexFtsSearch` (with the hint from Rule 3). So:

- **Text/user-supplied search terms → always a bound parameter.** They are arbitrary input;
  they must never be concatenated into statement text.
- **Geo coordinates → inline, after validating them into a shape that cannot carry a quote.**

Minimum validation before inlining a coordinate:

```java
if (!Double.isFinite(lat) || !Double.isFinite(lon)) reject();   // NaN fails every comparison,
if (lat < -90 || lat > 90) reject();                            // so it passes range checks
if (lon < -180 || lon > 180) reject();
if (!DISTANCE_PATTERN.matcher(distance).matches()) reject();    // ^\d+(\.\d+)?(mm|cm|in|yd|ft|km|mi|m)$
```

Then emit with `Double.toString()`, which is locale-independent (`String.format` with a
default locale will happily produce `47,4979` and corrupt the JSON) and always valid JSON.

If you cannot validate an input into a closed shape, do not inline it. Accept the primary
scan, or restructure the query.

### Rule 2 — `LIMIT` and `OFFSET` must be literals

A parameterised `LIMIT` is not pushed into the FTS scan. The search service returns *every*
match, the query service fetches and sorts all of them, and then discards the tail.

```
LIMIT $limit   →  362 ms   (1004-hit term, 50 rows wanted)   (7.6.11: 359 ms)
LIMIT 50       →   23 ms                                     (7.6.11:  19 ms)
```

Validate the integers (positive, capped, non-negative offset) and concatenate them. They are
ints you control; there is no injection surface.

### Rule 3 — Pin the scan with `USE INDEX` when you need `SEARCH_SCORE()`

With a text `SEARCH()` **and** a scalar predicate, the planner builds an `IntersectScan`
over the FTS index *and* the GSI. Rows that reach the result via the GSI arrive with
`SEARCH_SCORE()` **MISSING** — not null, absent.

```
text + category + rating, no hint  →  50, 50, 50, 40 of 50 rows had no score (four runs)
same shape, four other categories  →  50, 50, 38, 12 of 50 rows had no score
same queries, hinted               →  0 missing
```

(7.6.11 showed the same thing on a text + `category` query alone: 48 of 50. On 8.0.2 a
`category`-only filter kept its scores and it took the `rating` predicate as well to trigger
it — so do not treat any particular predicate combination as safe, only the hint.)

`ORDER BY SEARCH_SCORE(...) DESC` then sorts on a mostly-absent value, so the endpoint
quietly returns badly ranked results. Nothing fails; the output is just wrong.

```sql
FROM `b`.`s`.`c` AS p USE INDEX (places_text_idx USING FTS)
```

The hint takes the GSI out of the plan, making `category`/`rating` post-filters. That is a
deliberate trade: correct ranking costs you the GSI narrowing (§6).

Apply the hint **only when a text search is present**. A query with no `SEARCH()` has no
score to protect and should be left unhinted so it can use its GSI — that path is ~6 ms.

### Rule 4 — Never put two `SEARCH()` calls on the same keyspace

This is the rule with the largest effect on a query that filters by text *and* geo, and the
one that is hardest to guess from the statement, because the statement looks natural:

```sql
WHERE SEARCH(p, $ftsText, {"index": "places_text_idx", "out": "txt"})
  AND SEARCH(p, {…30km…},  {"index": "places_geo_idx",  "out": "geo"})
```

Two `SEARCH()` calls on the same alias force an `IntersectScan`, and the planner then
**re-checks both `search()` predicates in a `Filter` after the `Fetch`**:

```
IntersectScan[IndexFtsSearch(text_idx), IndexFtsSearch(geo_idx)]
  → Fetch → Filter(search(p, {…market…}) and search(p, {…30km…}))
```

Re-checking a `search()` predicate outside a scan means rebuilding the document in memory
according to the FTS index mapping and running the query against it — once per surviving
document, per index. That is the whole cost. It scales with the size of the **intersection**,
not with the number of hits:

```
text + geo,   1 km →   1 row  →     7 ms
text + geo,   5 km →   5 rows →    45 ms   ( 9.1 ms/row)
text + geo,  10 km →  21 rows →   381 ms   (18.1 ms/row)
text + geo,  30 km →  46 rows →   492 ms   (10.7 ms/row)
text + geo, 500 km → 167 rows →  2689 ms   (16.1 ms/row)
```

The per-row price is set by the index **mapping**, not by the query — a document has to be
re-indexed either way:

```
geo × geo   (tiny mapping: one geopoint)      603 rows → 131 ms →  0.22 ms/row
text × geo  (match on one field)               45 rows → 171 ms →  3.8  ms/row
text × geo  (match on the _all composite)      45 rows → 477 ms → 10.6  ms/row
```

**`LIMIT` helps only until it doesn't.** On 8.0.2 a limit *below* the intersection size stops
the scan early; reach the end of the intersection — or sort, or count — and the full price is
back:

```
LIMIT  1 →   7 ms        LIMIT 45 (= all matches) → 481 ms
LIMIT 20 →  16 ms        LIMIT 50 (> all matches) → 473 ms
                         ORDER BY rating LIMIT 20 → 478 ms
```

Since a real query almost always sorts, treat this as "no help". (On 7.6.11 there was no
pushdown at all: `LIMIT 1` cost the same 510 ms as `LIMIT 20`.)

A **single** `SEARCH()` never pays this. The plan still shows the `search()` in the `Filter`,
but at runtime the check is skipped, because every row provably came from that one scan:

```
text + category, 978 rows fetched → 349 ms → 0.36 ms/row   (plain KV fetch, no re-check)
```

**The fix: one FTS index containing both the text fields and the geopoint, and one
`SEARCH()` with a `conjuncts` query.**

```sql
WHERE SEARCH(p, {"conjuncts": [$ftsText,
                               {"location": {"lon": 19.0402, "lat": 47.4979},
                                "distance": "30km", "field": "location"}]},
             {"index": "places_combined_idx", "out": "txt"})
```

Same 45 rows, `IndexFtsSearch(places_combined_idx)` and no `IntersectScan`:

```
two indexes, IntersectScan   →  481 ms
one combined index           →   28 ms
```

Note that Rule 1 still holds and still composes: the geo conjunct is an **inline literal** so
the planner can see it, while `$ftsText` stays a **bound parameter** inside the same inlined
object. The planner does not need to see the text conjunct — the geo one next to it is enough
for it to choose the FTS index (verified: `IndexFtsSearch` either way).

**Scoring is the second reason.** With an `IntersectScan` of two FTS scans, the *first
execution of a query shape* can return rows with no `SEARCH_SCORE()` at all on identical,
fully indexed data; a repeat then has them all:

```
7.6.11:  term A, 1st run: 44 of 44 missing   2nd run: 0 missing
         term B, 1st run: 23 of 37 missing   2nd run: 0 missing
         term C, 1st run:  0 missing
8.0.2:   14 fresh query shapes, 1st run: 0 missing every time
```

Not deterministic, and not tied to indexing having just finished. It did not reproduce at all
on 8.0.2 — but "could not reproduce" is weaker than "fixed", and a single scan makes the
question moot anyway, along with the cost. If you are stuck with the intersect, treat relevance sort as
best-effort there, document it, and never assert "all rows scored" on a *single* execution in
a test — warm the query up first, or the test is flaky (this is how it was found).

The price of the fix is a third FTS index to build and keep in memory. Weigh that against
keeping two lean ones; going the other way — keeping *only* the combined index — costs
nothing at query time, since a single scan is a single scan whichever fields the mapping
happens to contain. If you do not need the score at all, Rule 5 is cheaper still and needs
no new index.

### Rule 5 — Without a score, intersect ids instead of searching twice

Rule 4's problem is that both `SEARCH()` calls live in the same query block. Move each into
its own subquery and the intersection becomes an ordinary set operation on document ids —
no `IntersectScan`, so no per-document re-check, and the outer statement reads only the
documents that survived:

```sql
WITH txt AS (SELECT RAW META(t).id FROM `b`.`s`.`c` AS t
             USE INDEX (places_text_idx USING FTS)
             WHERE SEARCH(t, $ftsText, {"index": "places_text_idx"})),
     geo AS (SELECT RAW META(g).id FROM `b`.`s`.`c` AS g
             WHERE SEARCH(g, {"location": {"lon": 19.0402, "lat": 47.4979},
                              "distance": "30km", "field": "location"},
                          {"index": "places_geo_idx"}))
SELECT …
FROM   `b`.`s`.`c` AS p
USE KEYS ARRAY_INTERSECT(txt, geo)
WHERE  p.category = $category AND p.rating >= $minRating
ORDER BY p.rating DESC LIMIT 20
```

```
two SEARCH() calls, IntersectScan   494 ms
one SEARCH() over a combined index   28 ms
WITH + USE KEYS ARRAY_INTERSECT      13 ms      ← no extra index needed
```

The id subqueries are **covered** — the plan shows `cover(search(…))` and `cover(meta(t).id)`,
so no document is fetched to produce them: 978 and 1006 ids in ~5 ms each. Only the
intersection is read, by key.

It holds up as the sets grow, where the intersect degrades badly:

| intersection | `USE KEYS` | `IntersectScan` |
| --- | --- | --- |
| 45 | 13 ms | 494 ms |
| 147 | 16 ms | 2626 ms |
| 978 | 69 ms | 370 ms |

(The intersect column is not monotone: the per-row re-check price varies with the query,
measured between 0.4 and 18 ms. Do not fit a line through it — just note the direction. The
978-row row is the widest possible radius, where the geo side matches everything.)

**What you give up:**

- **`SEARCH_SCORE()`.** The search is in a subquery; the outer statement has nothing to
  reference. This is the whole reason to keep a combined index around for relevance-sorted
  queries and use this shape only for `ORDER BY` on a stored field.
- **Memory.** Both id arrays materialise in the query service. 20 000 UUIDs ≈ 700 KB is
  nothing; tens of millions is not. If one side can match most of the collection, narrow it
  first or use the combined index.
- **Pushdown.** `USE KEYS` is a key scan, so scalar filters and the sort run after the fetch.
  Fine while the intersection is small.

**Adding the GSI as a third id list** works — `SELECT RAW META(c).id … WHERE c.category = $x`
is covered by the composite index — and keeps the fetch down to the final rows. But it only
pays off when that predicate is *selective*, and the query builder usually cannot know:

```
category + rating (21 ids), 978-row intersection →  72 ms  vs 73 ms  — no difference
rating >= 3.5 (7816 ids),    45-row intersection →  26 ms  vs 14 ms  — twice as slow
```

Default to two lists and ordinary predicates; add the third only where you know the selectivity.

**Do not stage the ids through a document.** A tempting variant is to have the search write
its id list into a scratch document and read it back. In the shape above the ids never leave
the cluster in the first place — the query service intersects them in memory, in one round
trip. A staging document only adds a KV write, a read, a TTL to manage and garbage to collect.
The same applies to doing the intersection in application code: it works, and costs two extra
round trips plus the id lists on the wire.

### Rule 6 — Composite GSI column order decides what is usable

`(category, rating)` serves `category = ?`, and `category = ? AND rating >= ?`. It does
**not** serve `rating >= ?` alone — `rating` is not a prefix, so that query goes to
`PrimaryScan3`.

```
rating only, composite index only  →  183 ms  (PrimaryScan3)   (7.6.11: 214 ms)
rating only, plus (rating) index   →   14 ms                   (7.6.11:   8 ms)
```

Verified by dropping the dedicated index and reading the plan, not by assuming: with
`idx_places_rating` gone the planner goes straight to `PrimaryScan3(#primary)` even though a
composite index containing `rating` exists.

Enumerate the filter combinations your API actually allows and check each one's plan. A
filter that is optional in the API is a filter that will arrive alone.

### Rule 7 — A query with no predicates is a full scan

`SELECT … ORDER BY rating DESC LIMIT 50` with no `WHERE` is `PrimaryScan3` plus a sort of
everything: ~180 ms at 20 k documents (7.6.11: ~300 ms), and linear from there. Either require at least one
filter, or accept it knowingly.

## 4. Designing the FTS index

Key points for an index that `SEARCH()` can use from N1QL, in the JSON definition:

- **`doc_config.mode: "scope.collection.type_field"`** and a `types` key of
  `"<scope>.<collection>"` — this is what binds the index to a non-default collection.
- **`sourceName`** is the bucket.
- **`default_mapping.enabled: false`** with an explicit type mapping, so you index the
  fields you meant to and nothing else.
- **`include_in_all: true`** on text fields puts them in the `_all` composite field, which is
  what makes an unqualified `{"match": "..."}` search every field at once. Without it, a
  general search box has nothing to search.
- **Geopoints** are a field of `"type": "geopoint"` on the *object* holding the coordinates.
  Couchbase accepts several document shapes; `{"lon": ..., "lat": ...}` matches the query
  syntax exactly and is the least confusing.
- **Analyzer per field.** `standard` for prose, `keyword` for tags/codes/postcodes you want
  matched whole. Getting this wrong is invisible until someone searches for `open-24-7` and
  gets nothing.
- **`docvalues: true`** where you may want to sort or facet on the field later.
- **`planParams` decide where the index lives.** `indexPartitions` is what spreads an index
  across the nodes running the search service; the default of 1 puts all of it on one node
  regardless of how many there are. Measured on six nodes: 3 indexes × 3 partitions × 2
  copies = 18 pindexes, six on each of the three search nodes. `numReplicas: 0` means losing
  that node loses the index until it is rebuilt — and `1` means losing it fails queries until
  the node is failed over (§0b). A definition exported from a single-node dev cluster carries
  the single-node defaults, so treat them as environment configuration and override them per
  deployment rather than shipping one file per cluster size.
- **Keep the mapping as small as the queries allow.** Beyond index size, the mapping sets the
  price of a re-check when one is forced (Rule 4): a mapping covering a long description and
  a review array costs ~10 ms per document there, a single geopoint ~0.2 ms.

**Which indexes to build** follows from which combinations of FTS predicates the API allows.
Every combination that can arrive in one request wants an index that can serve it in one
scan. A text index, a geo index and a combined text+geo index is a reasonable answer for an
API where `q` and `lat`/`lon` are independently optional; a single combined index is a
simpler one, at the cost of a fatter mapping on the text-only path.

Ship the definitions as files in version control and create them from the application at
startup (check existence, create if missing). Keeping them only in a provisioning script
means a fresh environment silently lacks an index that was added later; keeping them in the
app means one code path covers production, a developer machine and a Testcontainers instance.
Rewrite `sourceName` and the `types` key from configuration when you load them, so the same
file works against any bucket/scope/collection.

### 4a. A dynamic sub-mapping can't opt out of `_all`

Everything above assumes fixed, enumerable field names. When a field's keys genuinely are
not known in advance (this codebase's `attributes`: freeform, ≤3 levels deep, keys that
change over time), the only correct index-side answer is a dynamic sub-mapping —
`"attributes": {"dynamic": true, "enabled": true}` under the type mapping's `properties`,
plus `"index_dynamic": true` at the top of `mapping` (that flag gates *all* dynamic
detection anywhere in the tree; everything else stays `"dynamic": false` and unaffected). A
flattened array of `{path, value}` pairs was considered and rejected: Couchbase FTS/bleve
has no nested-object query semantics, so a `conjuncts` of `path=X` and `value=Y` against an
array field can match `path=X` from one element and `value=Y` from a different one — exactly
the false-positive a field-scoped filter must not produce. A real nested object with dynamic
detection gives every leaf its own true dotted-path field (`attributes.amenities.parking.type`),
so no such cross-matching is possible.

The cost: a dynamically detected field always gets `include_in_all: true` — verified against
[bleve's field-mapping source](https://github.com/blevesearch/bleve/blob/master/mapping/field.go)
and the [FTS child-field docs](https://docs.couchbase.com/server/7.2/fts/fts-type-mappings-add-child-field-include-in-all-field.html);
unlike an explicit field (§4's `include_in_all: true` bullet), there is no per-subtree
override to turn this off. If the index also backs an unqualified `{"match": "..."}` search
(Rule 1's `_all` default field), that search will silently start matching inside the dynamic
subtree too. The fix is at the query side, not the mapping side: stop relying on the
implicit `_all` default and search a named `disjuncts` list of the fields that should be in
scope instead (this codebase's `PlaceSearchService.TEXT_SEARCH_FIELDS`). That also changes
what an `"operator": "and"` match means — "all terms within one field" instead of "all terms
somewhere in the shared `_all` bag" — worth a regression test if anything depends on the old
cross-field behaviour.

The field-scoped query itself (one `match` per requested field path, `conjuncts`-joined for
the POST endpoint) stays a **bound parameter**, unlike the geo query object (Rule 1) —
verified with `explain=true`: `IndexFtsSearch(places_text_idx)`, no `PrimaryScan3` fallback,
scores intact. Rule 1's inlining requirement is specifically about the planner choosing
*between index candidates* at plan time; a field-scoped `match` targets whichever index the
`USE INDEX` hint already pinned, so there is nothing for the planner to decide from the
query object's shape.

The `_all` shortcut this section narrows away is still reachable deliberately, opt-in, via
`GET ...&includeAttributes=true`: `textQuery()` then builds a single query against the bare
default field (no `"field"` key, same shape the pre-`attributes` version of this endpoint
always used) instead of the `disjuncts` list, since `attributes.*` has no one fixed name to
add there but is unconditionally in `_all` regardless of which leaf path matched.

### 4b. Seven query kinds, one query-building function

`PlaceSearchService.queryFor(type, text, field, matchAll)` is the single place that turns a
`SearchCriteria.QueryType` into an FTS query object, shared by the GET endpoint's `q`
(`textQuery()`) and the POST endpoint's per-field queries (`fieldQueriesQuery()`) alike -
both call sites just supply a different `field` and get the same seven-way `switch`. Only
`MATCH` carries an `"operator"` (and/or): bleve's other query kinds - `match_phrase`, `term`,
`prefix`, `wildcard`, `regexp`, `fuzzy` - take the query text as one unit (a phrase, a raw
term, a pattern), so there is no second token to combine it with.

The kinds split into two families by whether the field's analyzer runs on the query text.
**Correction:** an earlier version of this section put `fuzzy` in the analyzed family by
analogy with `match` - wrong. bleve's fuzzy query is a *term* query with an edit-distance
bound: it enumerates indexed terms within that distance via a Levenshtein automaton and
OR-combines the matches, entirely against the raw term dictionary, with no analyzer step -
see [bleve's query docs](https://blevesearch.com/docs/Query/). It belongs with `term` below.

| Family | Kinds | Behaviour |
| --- | --- | --- |
| Analyzed | `match`, `match_phrase` | Query text goes through the same `standard` analyzer as the indexed content - case and tokenization match automatically |
| Raw | `term`, `prefix`, `wildcard`, `regexp`, `fuzzy` | Query text is compared directly against the *stored* terms, which are already lower-cased by the standard analyzer at index time - an upper-case query will not match |

This is not a bug to normalise away: it is what these query kinds mean in Couchbase FTS, and
hiding it (e.g. by lower-casing every query server-side) would make `term`/`prefix` behave
unlike a plain Couchbase FTS query does anywhere else. It is, however, an easy way to get a
confusing zero-result query - worth an explicit line in any client using these two modes.
`fuzzy` also being a raw/term-dictionary query, rather than an analyzed one, is very likely
relevant to §4c below: it is the only one of the seven kinds whose match list comes from
*enumerating and merging multiple raw terms* rather than resolving directly to one, which is
a plausible place for whatever the `Fetch`-stage defect turns out to be.

### 4c. `fuzzy` + `Fetch` returns zero rows (measured on 8.0.0)

Discovered while verifying §4b's seven kinds end to end: `queryType=fuzzy` reliably returns
**0 rows** through this API, on every field, at every `fuzziness` (0, 1 and 2 all reproduce
it) - not because nothing matches, but because the `Fetch` operator drops every row the FTS
scan found. Isolated with `EXPLAIN` and a minimal repro against `places_text_idx`:

```sql
-- covered (id + score only, no Fetch in the plan) - finds and scores 3 rows correctly
SELECT META(p).id AS id, SEARCH_SCORE(p.txt) AS score FROM `demo`.`app`.`documents` AS p
USE INDEX (places_text_idx USING FTS)
WHERE SEARCH(p, {"fuzzy":"fee","fuzziness":2}, {"index":"places_text_idx","out":"txt"})
-- -> 3 results, plan: IndexFtsSearch -> Filter -> InitialProject

-- same query, one extra projected field forces a Fetch - 0 results
SELECT META(p).id AS id, p.name, SEARCH_SCORE(p.txt) AS score FROM `demo`.`app`.`documents` AS p
USE INDEX (places_text_idx USING FTS)
WHERE SEARCH(p, {"fuzzy":"fee","fuzziness":2}, {"index":"places_text_idx","out":"txt"})
-- -> 0 results, plan: IndexFtsSearch -> Fetch -> Filter -> InitialProject
```

The same three ids the covered query returns are trivially fetchable by a plain
`... USE KEYS [id1, id2, id3]` query with `p.name` projected - so the documents exist, are
reachable by key, and the FTS scan itself found and scored them correctly. Only the
`Fetch` step immediately downstream of an `IndexFtsSearch(fuzzy)` operator loses them. Ruled
out as causes: the specific projected field (reproduces with just `p.name` alone, and with
`p.attributes` alone), the `out` name (reproduces with it omitted), `ORDER BY` (reproduces
with none), and an explicit vs. implicit `field` in the fuzzy query object (both reproduce).
Every other query kind (`match`, `match_phrase`, `term`, `prefix`, `wildcard`, `regexp`)
goes through the identical `IndexFtsSearch -> Fetch` shape without issue.

This looks like a genuine server-side defect specific to `fuzzy`, not an application bug -
but it has only been measured on **8.0.0** (this project downgraded from 8.0.2 mid-project;
see the version note near the top of this file). Whether it reproduces on 8.0.2 is unverified.
Treat `queryType=fuzzy` as broken until re-measured on a version where a Fetch after a fuzzy
scan is confirmed to work, and re-check with `EXPLAIN` (the `IndexFtsSearch -> Fetch` shape
above) rather than trusting a result count alone.

## 5. Security boundary

| Part of the statement | Treatment |
| --- | --- |
| text search term | **bound parameter** — never in statement text |
| category, rating, any user-supplied scalar | **bound parameter** |
| field-scoped query `field` and `query` (§4a) | **bound parameter**, inside the same JSON object as the text search term — both are structured JSON values, never concatenated into statement or FTS-query text. A `field` regex exists but is a UX check (clean 400 instead of a confusing empty result), not a security boundary — there is deliberately no allowlist |
| lat / lon | inline, after finite + range validation (Rule 1) |
| distance | inline, after regex validation |
| limit / offset | inline, after integer + bound validation |
| bucket / scope / collection / index names | from configuration, validated against `[A-Za-z0-9_.\-%]+` at startup |

Keyspace and index names cannot be bound as parameters, so they must come from configuration
rather than from a request, and be validated once at startup rather than per query.

Worth testing explicitly: send `" OR 1=1 --`, `'; DROP COLLECTION x; --`, and a payload that
mimics FTS query JSON (`{"match":"x"}} AND SEARCH(...)`) as the search term. Correct
behaviour is a 200 with the string treated as text.

## 6. Performance model

What determines cost, in order of impact:

1. **Whether more than one `SEARCH()` is in play.** An `IntersectScan` of two FTS scans adds
   a per-document re-check worth ~10 ms with a rich mapping (Rule 4) — an order of magnitude
   above everything else on this list.
2. **Whether the `LIMIT` reached the scan.** If it did, you pay for ~`limit` documents. If a
   post-filter follows the scan, the engine must fetch enough matches to satisfy the filter —
   potentially all of them.
3. **How many documents the scan matched**, since each match may be fetched.
4. **The sort.** Sorting on a non-indexed field forces the fetch of every matching document.

Representative timings (20 k docs, `limit=50`, warm):

| Query | Time | Note |
| --- | --- | --- |
| `category` (+ `rating`) via GSI | ~4 ms | limit pushed down |
| geo 2 km (15 matches) | ~5 ms | |
| `rating` only, with its own index | ~7 ms | |
| **text + geo, id intersect (Rule 5)** | **~13 ms** | two covered id scans, then a key scan |
| text only | ~16 ms | limit pushed into FTS |
| **text + geo, one combined index** | **~28 ms** | one scan, then post-filter |
| geo 25 km (~1000 matches) | ~130 ms | fetch dominates |
| no filters at all | ~180 ms | primary scan + sort |
| text + `category` + `rating` | ~346 ms | post-filter, no limit pushdown |
| ~~text + geo, two indexes~~ | ~~~494 ms~~ | intersect + per-document re-check (Rule 4) |

The jump from 18 ms to 350 ms when a category filter is added is Rule 3's trade-off, not a
bug. If that matters more than exact scoring, move the scalar fields into the FTS index and
express everything as one `SEARCH()`.

## 7. `out` names and `SEARCH_SCORE()`

`out` is **not** required. Two `SEARCH()` calls without out names run fine, a bare
`SEARCH_SCORE()` still returns a score, and even duplicate out names are accepted rather than
rejected — all verified.

What `out` buys you is knowing *which* search a score came from. With two searches and no
names, `SEARCH_SCORE()` returns a number with no way to say whether it is the text relevance
or the geo match. Name every search as soon as there is more than one, and reference scores
as `SEARCH_SCORE(alias.outname)`.

`SEARCH_META(alias.outname)` gives the id, score and match locations for the same search.

## 8. Verifying — the part that matters most

Nothing above should be trusted from reading. Every claim here was produced this way, and
every claim should be re-checked on a new version or a new dataset.

**Read the plan.** `EXPLAIN <statement>` and look at the scan operators:

| What you see | What it means |
| --- | --- |
| `IndexFtsSearch` + index name | the FTS index is doing the work |
| `IndexScan3` + index name | a GSI is doing the work |
| `IntersectScan` over several | more than one index, results intersected |
| **`PrimaryScan3` / `#primary`** | **full collection scan — almost always a defect** |

`PrimaryScan3` in a plan that names an FTS index in its `SEARCH()` is the signature of
Rule 1: the index was named but not used.

`IntersectScan` over two `IndexFtsSearch` operators is the signature of Rule 4. The `Filter`
below it will repeat both `search()` calls; with a single scan the same `Filter` text appears
but costs nothing, so read the scan, not the filter.

**`WITH` bindings are not planned as operators.** A Rule 5 statement explains as a bare
`KeyScan` — the subqueries appear under `~children[0].bindings[].expr` as compiled
*expression text*, not as a nested operator tree. Read the index out of that text if you want
the full picture (`cover(search(…))` there also confirms the id list is answered without a
fetch); an operator walker alone will silently under-report.

**Time a `COUNT(*)`, not just the rows.** `SELECT COUNT(*) … WHERE <predicates>` strips out
projection, fetch and sort, so what remains is the scan and whatever the engine still has to
do per document. Rule 4 was isolated exactly this way: single searches counted 1000 hits in
5 ms, while the intersection of the same two counted 43 in 507 ms — no projection involved,
so it could not be the fetch.

**Compare against the FTS service directly.** `POST /api/index/<name>/query` on port 8094
answers in ~1–2 ms. If the same predicate costs hundreds of milliseconds through N1QL, the
difference is the N1QL side — pushdown, fetch or sort — not the index.

**Isolate one variable at a time.** The findings above came from binary-searching the
difference between a fast statement and a slow one: parameter vs literal, hint vs no hint,
projection by projection. A whole statement compared against another whole statement teaches
nothing.

**Expose the plan through the API.** An `explain=true` query parameter that returns the scan
operators alongside the results turns "which index did that use" from an investigation into a
single call, and lets tests assert on it.

**Assert plans in tests.** A test that checks only the rows will pass while performance
silently collapses. Assert the operator:

```java
assertThat(response.plan()).anyMatch(step -> step.contains("IndexFtsSearch(places_text_idx)"));
```

**Wait for indexing before drawing conclusions.** FTS ingests asynchronously; after a bulk
load, `/api/index/<name>/count` must reach the document count before search results mean
anything. Partial results during ingestion look exactly like a broken query.

**If the count stops climbing, check the FTS memory quota before anything else.** Building
three indexes over 20 k × 5.3 KB documents at once does not fit in a 512 MB FTS quota: the
herder gets two thirds of it, starts throttling, and the counts freeze — here at ~17 000 of
20 000, with no error anywhere except `indexing over indexQuota` repeated in
`/opt/couchbase/var/lib/couchbase/logs/fts.log`. It looks exactly like a stuck cluster.
Doubling the quota to 1024 MB finished all three in ~2 minutes. Steady-state usage afterwards
was ~220 MB, so sizing on the finished index is misleading — the build peak is what matters.

## 9. Checklist

For a review, or as acceptance criteria in a spec.

- [ ] Geo query object inlined from validated finite doubles; user text bound as a parameter
- [ ] `Double.toString()` (or an explicitly locale-independent format) for inlined numbers
- [ ] `LIMIT`/`OFFSET` are validated integer literals, not parameters
- [ ] `USE INDEX (… USING FTS)` present exactly when a text search is, and absent otherwise
- [ ] At most one `SEARCH()` per keyspace alias and query block; multiple FTS conditions
      expressed as `conjuncts`/`disjuncts` over an index that covers all the fields involved,
      or as id subqueries intersected with `USE KEYS ARRAY_INTERSECT` (Rule 5)
- [ ] An FTS index exists for every combination of FTS predicates the API allows, unless that
      combination is served by the id-intersect shape
- [ ] Queries that do not need `SEARCH_SCORE()` are not paying for a scan that produces it
- [ ] Relevance sort documented as best-effort anywhere two FTS scans still intersect
- [ ] A GSI exists for every filter combination the API permits, including each filter alone
- [ ] Unfiltered queries are either rejected or knowingly accepted as a full scan
- [ ] `EXPLAIN` checked for every combination; no `PrimaryScan3` where an index was intended,
      and no `IntersectScan` over two `IndexFtsSearch` operators
- [ ] Plans asserted in tests, not just result rows
- [ ] Index definitions in version control and created by the application, not only by a script
- [ ] Keyspace and index names come from configuration and are validated at startup
- [ ] Hostile-input tests for the search term
- [ ] Tests wait for FTS ingestion; two-index score assertions warm up first
- [ ] Any dynamically-mapped field is excluded from the default/`_all`-scoped search path
      (query a named field list instead), since it cannot opt out of `include_in_all` (§4a)
- [ ] Non-analyzed query kinds (`term`/`prefix`/`wildcard`/`regexp`) documented as comparing
      against raw, lower-cased indexed terms - not the field's analyzer output (§4b)
- [ ] `queryType=fuzzy` re-verified with `EXPLAIN` on the target Couchbase version before
      relying on it - confirmed broken (0 rows through any `Fetch`) on 8.0.0 (§4c)

## 10. Symptom → cause

| Symptom | Likely cause |
| --- | --- |
| Query is orders of magnitude slower than the FTS service alone | Rule 1 (parameterised geo query) or Rule 2 (parameterised `LIMIT`) |
| `EXPLAIN` shows `PrimaryScan3` despite naming an FTS index | Rule 1 |
| Relevance order looks arbitrary; many rows have no score | Rule 3 (GSI joined the intersect) |
| Adding a second `SEARCH()` costs 10× and `LIMIT` no longer helps | Rule 4 (per-document re-check after the intersect) |
| Cost tracks the size of the intersection, not the number of hits | Rule 4 |
| Scores missing on the first call, fine afterwards | Rule 4 (two FTS scans intersecting) |
| One filter is fast, the same filter alone is slow | Rule 6 (not a prefix of the composite index) |
| Two FTS predicates needed, but no index has both fields | Rule 5 (intersect ids) or build a combined index (Rule 4) |
| `SEARCH_SCORE()` is always null | the search sits in a subquery — that is Rule 5's trade |
| Search returns fewer results than expected right after a load | FTS still ingesting (§8) |
| Indexed document count freezes short of the total, no error | FTS memory quota too small for the build (§8) |
| A tag or code never matches | `standard` analyzer where `keyword` was meant (§4) |
| An unqualified search matches nothing | `include_in_all` not set on the fields (§4) |
| An unqualified search matches a field it shouldn't | a dynamic sub-mapping's fields are always in `_all`, with no opt-out — search a named field list, not `_all` (§4a) |
| `term`/`prefix`/`wildcard`/`regexp` query matches nothing an equivalent `match` would find | query text not lower-cased — these kinds bypass the analyzer and compare raw stored terms (§4b) |
| `fuzzy` query returns 0 rows despite `EXPLAIN` showing `IndexFtsSearch` found matches | known 8.0.0 issue: `Fetch` after a fuzzy scan drops every row, even for ids that fetch fine by key (§4c) |
| Query works locally, fails on a fresh environment | index created by hand, not by the application (§4) |
