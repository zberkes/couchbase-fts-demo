# Combining FTS and N1QL in one Couchbase query

A working guide to driving Couchbase Full Text Search from inside SQL++ (N1QL) with
`SEARCH()`, while keeping ordinary predicates on GSI. Written for a developer picking this
up cold, and structured so it can prime an AI agent during spec-driven development.

**Provenance.** Every number and behaviour below was measured on Couchbase Server 7.6.11
Enterprise (single node, Docker) with Java SDK 3.11.3 and Spring Boot 4.1, against a
collection of 20 000 JSON documents averaging ~5.3 KB. Behaviour that depends on the query
planner is version- and statistics-sensitive: treat the *rules* as durable and the
*numbers* as illustrative, and re-verify with `EXPLAIN` on your own data. §8 says how.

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
parameterised geo query  →  PrimaryScan3(#primary)   777 ms
inlined geo query        →  IndexFtsSearch(geo_idx)    6 ms
```

There is no error, no warning — only a query that got 130× slower and will get worse as the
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
LIMIT $limit   →  359 ms   (992-hit term, 50 rows wanted)
LIMIT 50       →   19 ms
```

Validate the integers (positive, capped, non-negative offset) and concatenate them. They are
ints you control; there is no injection surface.

### Rule 3 — Pin the scan with `USE INDEX` when you need `SEARCH_SCORE()`

With a text `SEARCH()` **and** a scalar predicate, the planner builds an `IntersectScan`
over the FTS index *and* the GSI. Rows that reach the result via the GSI arrive with
`SEARCH_SCORE()` **MISSING** — not null, absent.

```
text + category, no hint   →  48 of 50 rows had no score
text + category + rating   →  16 of 16 rows had no score
same queries, hinted       →  0 missing
```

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
text + geo,  1 km →  0 rows →   5 ms
text + geo,  5 km →  5 rows →  39 ms   (7.8 ms/row)
text + geo, 10 km → 15 rows → 153 ms   (10.2 ms/row)
text + geo, 30 km → 43 rows → 507 ms   (11.8 ms/row)
```

The per-row price is set by the index **mapping**, not by the query — a document has to be
re-indexed either way:

```
geo × geo   (tiny mapping: one geopoint)       594 rows → 126 ms →  0.21 ms/row
text × geo  (match on one field)                43 rows → 185 ms →  4.3  ms/row
text × geo  (match on the _all composite)       43 rows → 507 ms → 11.8  ms/row
```

`LIMIT` does not help: `LIMIT 1` and `LIMIT 20` cost the same, because the intersection has to
be computed before anything can be discarded.

A **single** `SEARCH()` never pays this. The plan still shows the `search()` in the `Filter`,
but at runtime the check is skipped, because every row provably came from that one scan:

```
text + category, 1020 rows fetched → 369 ms → 0.36 ms/row   (plain KV fetch, no re-check)
```

**The fix: one FTS index containing both the text fields and the geopoint, and one
`SEARCH()` with a `conjuncts` query.**

```sql
WHERE SEARCH(p, {"conjuncts": [$ftsText,
                               {"location": {"lon": 19.0402, "lat": 47.4979},
                                "distance": "30km", "field": "location"}]},
             {"index": "places_combined_idx", "out": "txt"})
```

Same 21 rows, `IndexFtsSearch(places_combined_idx)` and no `IntersectScan`:

```
two indexes, IntersectScan   →  510 ms
one combined index           →   30 ms
```

Note that Rule 1 still holds and still composes: the geo conjunct is an **inline literal** so
the planner can see it, while `$ftsText` stays a **bound parameter** inside the same inlined
object. The planner does not need to see the text conjunct — the geo one next to it is enough
for it to choose the FTS index (verified: `IndexFtsSearch` either way).

**Scoring is the second reason.** With an `IntersectScan` of two FTS scans, the *first
execution of a query shape* can return rows with no `SEARCH_SCORE()` at all on identical,
fully indexed data; a repeat then has them all:

```
term A, 1st run: 44 of 44 missing   2nd run: 0 missing
term B, 1st run: 23 of 37 missing   2nd run: 0 missing
term C, 1st run:  0 missing
```

Not deterministic, not tied to indexing having just finished. It disappears with the single
scan, together with the cost. If you are stuck with the intersect, treat relevance sort as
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
two SEARCH() calls, IntersectScan   506 ms
one SEARCH() over a combined index   30 ms
WITH + USE KEYS ARRAY_INTERSECT      13 ms      ← no extra index needed
```

The id subqueries are **covered** — the plan shows `cover(search(…))` and `cover(meta(t).id)`,
so no document is fetched to produce them: 1020 and 976 ids in ~5 ms each. Only the
intersection is read, by key.

It holds up as the sets grow, where the intersect degrades badly:

| intersection | `USE KEYS` | `IntersectScan` |
| --- | --- | --- |
| 43 | 12 ms | 506 ms |
| 143 | 21 ms | 2714 ms |
| 1020 | 86 ms | 383 ms |

(The intersect column is not monotone: the per-row re-check price varies with the query,
measured between 0.4 and 19 ms. Do not fit a line through it — just note the direction.)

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
category = 'Farmers Market' (21 ids), 1020-row intersection →  79 ms  vs 86 ms  — marginal
rating >= 3.5 (7759 ids, no narrowing),  43-row intersection →  32 ms  vs 13 ms  — worse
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
rating only, composite index only  →  214 ms  (PrimaryScan3)
rating only, plus (rating) index   →    8 ms
```

Enumerate the filter combinations your API actually allows and check each one's plan. A
filter that is optional in the API is a filter that will arrive alone.

### Rule 7 — A query with no predicates is a full scan

`SELECT … ORDER BY rating DESC LIMIT 50` with no `WHERE` is `PrimaryScan3` plus a sort of
everything: ~300 ms at 20 k documents, and linear from there. Either require at least one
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

## 5. Security boundary

| Part of the statement | Treatment |
| --- | --- |
| text search term | **bound parameter** — never in statement text |
| category, rating, any user-supplied scalar | **bound parameter** |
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
| `category` (+ `rating`) via GSI | ~6 ms | limit pushed down |
| geo 2 km (20 matches) | ~7 ms | |
| `rating` only, with its own index | ~8 ms | |
| **text + geo, id intersect (Rule 5)** | **~13 ms** | two covered id scans, then a key scan |
| text only | ~18 ms | limit pushed into FTS |
| **text + geo, one combined index** | **~30 ms** | one scan, then post-filter |
| geo 25 km (~1000 matches) | ~145 ms | fetch dominates |
| no filters at all | ~300 ms | primary scan + sort |
| text + `category` + `rating` | ~350 ms | post-filter, no limit pushdown |
| ~~text + geo, two indexes~~ | ~~~510 ms~~ | intersect + per-document re-check (Rule 4) |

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
| A tag or code never matches | `standard` analyzer where `keyword` was meant (§4) |
| An unqualified search matches nothing | `include_in_all` not set on the fields (§4) |
| Query works locally, fails on a fresh environment | index created by hand, not by the application (§4) |
