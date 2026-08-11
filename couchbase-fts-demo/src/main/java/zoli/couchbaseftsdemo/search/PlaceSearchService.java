package zoli.couchbaseftsdemo.search;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.couchbase.client.java.Cluster;
import com.couchbase.client.java.json.JsonArray;
import com.couchbase.client.java.json.JsonObject;
import com.couchbase.client.java.query.QueryOptions;
import com.couchbase.client.java.query.QueryResult;

import zoli.couchbaseftsdemo.place.Address;
import zoli.couchbaseftsdemo.place.GeoPoint;
import zoli.couchbaseftsdemo.provision.CouchbaseProvisioner;

/**
 * Builds a single N1QL statement that combines both FTS indexes and the plain
 * N1QL predicates:
 * <ul>
 * <li>free text -> {@code SEARCH()} against the text FTS index</li>
 * <li>geo radius -> {@code SEARCH()} against the geo FTS index</li>
 * <li>both together, sorted by score -> a single {@code SEARCH()} with a {@code conjuncts}
 * query against the combined FTS index, which is an order of magnitude faster than
 * intersecting the two - see {@link #ftsCondition}</li>
 * <li>both together, sorted by anything else -> two id-list subqueries intersected with
 * {@code USE KEYS ARRAY_INTERSECT}, faster again but scoreless - see
 * {@link #usesKeyIntersect}</li>
 * <li>category / rating -> ordinary N1QL predicates, backed by the
 * {@code idx_places_category_rating} GSI when no SEARCH() is present</li>
 * <li>field-scoped queries (POST /api/places/search) -> one {@code SEARCH()} conjunct per
 * requested field path, e.g. {@code attributes.amenities.wifi}, always ANDed since each
 * pins a different field - see {@link #fieldQueriesQuery}</li>
 * </ul>
 * Each SEARCH() gets its own {@code out} name. That is not required to run - two
 * unnamed SEARCH() calls are accepted, and a bare {@code SEARCH_SCORE()} still returns
 * a score - but with two searches in play nothing then says <em>which</em> one the score
 * came from. The names let {@code SEARCH_SCORE(p.txt)} mean the text relevance
 * specifically, rather than whichever search the planner happened to score.
 */
@Service
public class PlaceSearchService {

    private static final Logger log = LoggerFactory.getLogger(PlaceSearchService.class);

    private static final String TEXT_OUT = "txt";
    private static final String GEO_OUT = "geo";

    /** The {@code {"index": "..."}} option inside a compiled WITH-binding subquery. */
    private static final Pattern SUBQUERY_INDEX = Pattern.compile("\"index\"\\s*:\\s*\"([^\"]+)\"");

    /** Everything except the bulky description/reviews fields. */
    private static final String PROJECTION = """
            META(p).id AS id, p.name, p.category, p.tags, p.address, p.location, \
            p.phone, p.website, p.rating, p.reviewCount, p.attributes""";

    private final Cluster cluster;
    private final SearchProperties properties;

    public PlaceSearchService(Cluster cluster, SearchProperties properties) {
        this.cluster = cluster;
        this.properties = properties;
    }

    public SearchResponse search(SearchCriteria criteria) {
        List<String> usedIndexes = new ArrayList<>();
        JsonObject params = JsonObject.create();
        String statement = buildStatement(criteria, usedIndexes, params);

        log.debug("Search N1QL: {} | params: {}", statement, params);

        long start = System.nanoTime();
        QueryResult result = cluster.query(statement, QueryOptions.queryOptions().parameters(params));
        List<PlaceHit> hits = result.rowsAsObject().stream().map(PlaceSearchService::toHit).toList();
        long tookMillis = (System.nanoTime() - start) / 1_000_000;

        List<String> plan = criteria.explain() ? explain(statement, params) : null;

        return new SearchResponse(hits.size(), criteria.limit(), criteria.offset(), tookMillis,
                expectedIndexes(criteria, usedIndexes), plan, hits);
    }

    /** Fills {@code usedIndexes} with the FTS indexes the statement pins, if any. */
    private String buildStatement(SearchCriteria criteria, List<String> usedIndexes, JsonObject params) {
        boolean keyIntersect = usesKeyIntersect(criteria);
        List<String> conditions = new ArrayList<>();
        StringBuilder statement = new StringBuilder();

        if (keyIntersect) {
            params.put("ftsText", textQuery(criteria));
            usedIndexes.add(properties.textIndex());
            usedIndexes.add(properties.geoIndex());
            statement.append(idSetCtes(criteria)).append(' ');
        } else {
            ftsCondition(criteria, conditions, usedIndexes, params);
        }
        scalarConditions(criteria, conditions, params);

        // No score on the key-intersect path: the search lives in a subquery, and there is
        // nothing in the outer statement for SEARCH_SCORE() to refer to.
        String scoreExpression = criteria.hasAnyText() && !keyIntersect
                ? "SEARCH_SCORE(p." + TEXT_OUT + ")"
                : "NULL";
        statement.append("SELECT ").append(PROJECTION)
                .append(", ").append(scoreExpression).append(" AS score")
                .append(" FROM ").append(properties.keyspace()).append(" AS p");
        if (keyIntersect) {
            statement.append(" USE KEYS ARRAY_INTERSECT(").append(TEXT_OUT).append(", ").append(GEO_OUT).append(")");
        } else {
            statement.append(indexHint(criteria, usedIndexes));
        }
        if (!conditions.isEmpty()) {
            statement.append(" WHERE ").append(String.join(" AND ", conditions));
        }
        statement.append(" ORDER BY ").append(orderBy(criteria));
        // Literals, not parameters: a parameterised LIMIT cannot be pushed down into the
        // FTS index scan, so the search service hands back every match and the query
        // service fetches and sorts all of them before discarding the tail (measured:
        // 355ms vs 20ms for a 978-hit term). Both values are validated ints.
        statement.append(" LIMIT ").append(criteria.limit())
                .append(" OFFSET ").append(criteria.offset());
        return statement.toString();
    }

    private void scalarConditions(SearchCriteria criteria, List<String> conditions, JsonObject params) {
        if (criteria.category() != null && !criteria.category().isBlank()) {
            conditions.add("p.category = $category");
            params.put("category", criteria.category());
        }
        if (criteria.minRating() != null) {
            conditions.add("p.rating >= $minRating");
            params.put("minRating", criteria.minRating());
        }
        if (criteria.maxRating() != null) {
            conditions.add("p.rating <= $maxRating");
            params.put("maxRating", criteria.maxRating());
        }
    }

    /**
     * Text and geo together, with no relevance sort to preserve, are answered by
     * intersecting two lists of document ids instead of searching. Each {@code SEARCH()}
     * sits alone in its own subquery, so neither pays the per-document re-check that an
     * {@code IntersectScan} forces (Rule 4 of docs/n1ql-fts-queries.md), and the outer
     * statement only reads the documents that survived. Measured against the same query
     * through the combined index: 13ms vs 28ms, and vs the two-SEARCH() intersect: 494ms.
     * <p>
     * The price is the score, which is why {@code sort=score} - the default - keeps the
     * combined index instead.
     */
    private boolean usesKeyIntersect(SearchCriteria criteria) {
        return criteria.hasText() && criteria.hasGeo() && criteria.sort() != SearchCriteria.SortBy.SCORE;
    }

    /**
     * The two id lists, named after the {@code out} names they replace. Deliberately only
     * the two FTS sides: category/rating stay ordinary predicates on the fetched documents.
     * A third, GSI-backed CTE intersected alongside them works and keeps the fetch down to
     * the final rows, but only pays off when the predicate is selective - {@code category}
     * on a 978-row intersection was 72ms against 73ms, while {@code rating >= 3.5} (7816
     * ids, no narrowing) made the same query 26ms instead of 14ms. The service cannot know
     * the selectivity, so it does not gamble.
     */
    private String idSetCtes(SearchCriteria criteria) {
        String keyspace = properties.keyspace();
        return ("WITH %s AS (SELECT RAW META(t).id FROM %s AS t USE INDEX (%s USING FTS)"
                + " WHERE SEARCH(t, $ftsText, {\"index\": \"%s\"})),"
                + " %s AS (SELECT RAW META(g).id FROM %s AS g"
                + " WHERE SEARCH(g, %s, {\"index\": \"%s\"}))")
                .formatted(TEXT_OUT, keyspace, properties.textIndex(), properties.textIndex(),
                        GEO_OUT, keyspace, geoQuery(criteria), properties.geoIndex());
    }

    /**
     * Adds the {@code SEARCH()} predicates, and records which FTS indexes they pin.
     * <p>
     * Text and geo together go to <em>one</em> index, not two. Two {@code SEARCH()} calls
     * on the same keyspace force an {@code IntersectScan}, and the planner then re-checks
     * both {@code search()} predicates in a {@code Filter} after the {@code Fetch} - once
     * per surviving document, by rebuilding that document in memory according to each
     * index mapping. A single scan skips that step entirely. The cost scales with the
     * size of the intersection, not with the number of hits: 5 rows 45ms, 21 rows 381ms,
     * 46 rows 492ms, 167 rows 2689ms (~11ms per row, of which ~10ms is the text mapping -
     * description plus every review, all fed into the {@code _all} composite field). The
     * same query as one conjunction over the combined index is <b>28ms</b>. Sorting by score gets more
     * reliable too: the missing-{@code SEARCH_SCORE()}-on-first-execution behaviour comes
     * from the intersect, so it cannot happen on this path.
     */
    private void ftsCondition(SearchCriteria criteria, List<String> conditions,
            List<String> usedIndexes, JsonObject params) {
        if (criteria.hasText()) {
            params.put("ftsText", textQuery(criteria));
        }
        if (criteria.hasFieldQueries()) {
            params.put("ftsFieldQueries", fieldQueriesQuery(criteria));
        }
        boolean hasAnyText = criteria.hasAnyText();

        if (hasAnyText && criteria.hasGeo()) {
            conditions.add("SEARCH(p, {\"conjuncts\":[%s, %s]}, {\"index\": \"%s\", \"out\": \"%s\"})"
                    .formatted(ftsTextArg(criteria), geoQuery(criteria), properties.combinedIndex(), TEXT_OUT));
            usedIndexes.add(properties.combinedIndex());
        } else if (hasAnyText) {
            conditions.add("SEARCH(p, %s, {\"index\": \"%s\", \"out\": \"%s\"})"
                    .formatted(ftsTextArg(criteria), properties.textIndex(), TEXT_OUT));
            usedIndexes.add(properties.textIndex());
        } else if (criteria.hasGeo()) {
            conditions.add("SEARCH(p, %s, {\"index\": \"%s\", \"out\": \"%s\"})"
                    .formatted(geoQuery(criteria), properties.geoIndex(), GEO_OUT));
            usedIndexes.add(properties.geoIndex());
        }
    }

    /**
     * The N1QL argument for whichever of {@code $ftsText} / {@code $ftsFieldQueries} are
     * bound - both, wrapped in their own conjuncts, when a GET-style {@code q} and a
     * POST-style field-scoped search are both present; otherwise whichever one is.
     */
    private static String ftsTextArg(SearchCriteria criteria) {
        if (criteria.hasText() && criteria.hasFieldQueries()) {
            return "{\"conjuncts\":[$ftsText, $ftsFieldQueries]}";
        }
        return criteria.hasFieldQueries() ? "$ftsFieldQueries" : "$ftsText";
    }

    /**
     * Every field the index puts in {@code _all} today, named explicitly. A dynamically
     * detected field (attributes.*, added for the field-scoped POST search below) cannot
     * opt out of {@code include_in_all}: Couchbase FTS/bleve has no such knob for a
     * {@code "dynamic": true} sub-mapping - a dynamically detected text field always
     * defaults to include_in_all=true (verified against bleve's field-mapping source and
     * the FTS docs; see docs/n1ql-fts-queries.md). Searching this fixed list instead of
     * the implicit {@code _all} default is what keeps plain {@code q} from matching inside
     * attributes, structurally, regardless of what the mapping does under the hood.
     */
    private static final List<String> TEXT_SEARCH_FIELDS = List.of(
            "name", "category", "description", "tags",
            "address.street", "address.city", "address.region", "address.country", "address.postalCode",
            "reviews.author", "reviews.comment");

    /**
     * The text query is always a bound parameter - including inside the inlined conjunction
     * of the combined-index path and inside the subquery of the key-intersect path. It is
     * arbitrary user input and must never reach the statement text. The planner does not
     * need to see it: alone in a statement there is nothing else to choose, and next to the
     * geo conjunct the geo half is enough (verified: {@code IndexFtsSearch} either way).
     * <p>
     * A disjunction over {@link #TEXT_SEARCH_FIELDS} by default - not a single unfielded
     * query against {@code _all} - which changes {@code matchAll=true} semantics for
     * {@code queryType=match}: "and" now means all query terms present <em>within one
     * field</em>, not scattered across the old {@code _all} bag - stricter, but the only
     * way to guarantee attributes.* is excluded (see {@link #TEXT_SEARCH_FIELDS}).
     * {@code includeAttributes=true} opts back into the plain {@code _all} default field
     * instead (no {@code field} key at all): attributes.* has no single fixed name to list
     * alongside {@link #TEXT_SEARCH_FIELDS}, but it is always in {@code _all} regardless
     * (that is the whole reason the exclusion needs the disjuncts in the first place), so
     * searching {@code _all} is exactly "everything, attributes included".
     */
    private static JsonObject textQuery(SearchCriteria criteria) {
        if (criteria.includeAttributes()) {
            return queryFor(criteria.queryType(), criteria.q(), null, criteria.matchAll());
        }
        JsonArray disjuncts = JsonArray.create();
        for (String field : TEXT_SEARCH_FIELDS) {
            disjuncts.add(queryFor(criteria.queryType(), criteria.q(), field, criteria.matchAll()));
        }
        return JsonObject.create().put("disjuncts", disjuncts);
    }

    /**
     * One conjunct per requested field path, each pinning its own {@code field} and its own
     * comparison mode - the per-field counterpart of {@link #textQuery}, used by the
     * field-scoped POST search. Bound as a parameter for the same reason {@code $ftsText}
     * is: it targets whichever FTS index is already selected (by the {@code USE INDEX}
     * hint), unlike the geo query, which must be inlined so the planner can pick the index
     * in the first place.
     */
    private static JsonObject fieldQueriesQuery(SearchCriteria criteria) {
        JsonArray conjuncts = JsonArray.create();
        for (SearchCriteria.FieldQuery fq : criteria.fieldQueries()) {
            conjuncts.add(queryFor(fq.type(), fq.query(), fq.field(), false));
        }
        return JsonObject.create().put("conjuncts", conjuncts);
    }

    /**
     * Builds the FTS query object for one comparison mode. {@code field} may be
     * {@code null} to fall back to the index's default field ({@code _all}) - only used by
     * {@link #textQuery} when {@code includeAttributes=true}. {@code matchAll} only affects
     * {@code MATCH}: bleve's other query types compare the text as a single unit (a phrase,
     * a raw term, a pattern) and have no multi-token "operator" to combine.
     * <p>
     * {@code TERM}, {@code PREFIX}, {@code WILDCARD}, {@code REGEXP} and {@code FUZZY} are
     * <b>not</b> run through the field's analyzer the way {@code MATCH}/{@code MATCH_PHRASE}
     * are - they compare directly against the raw indexed terms, which for every text field
     * here are lowercased by the standard analyzer at index time (yes, {@code FUZZY} too:
     * it is a term query with a bounded edit distance, not an analyzed match - see
     * docs/n1ql-fts-queries.md §4b). A query of {@code "Free"} will not match an indexed
     * {@code "free"} under these modes; callers need to lower-case the query text
     * themselves. This is real Couchbase FTS behaviour, not something to normalise away
     * here.
     */
    private static JsonObject queryFor(SearchCriteria.QueryType type, String text, String field, boolean matchAll) {
        JsonObject query = JsonObject.create();
        switch (type) {
            case MATCH -> query.put("match", text).put("operator", matchAll ? "and" : "or");
            case MATCH_PHRASE -> query.put("match_phrase", text);
            case TERM -> query.put("term", text);
            case PREFIX -> query.put("prefix", text);
            case WILDCARD -> query.put("wildcard", text);
            case REGEXP -> query.put("regexp", text);
            case FUZZY -> query.put("fuzzy", text).put("fuzziness", 2);
        }
        if (field != null) {
            query.put("field", field);
        }
        return query;
    }

    /**
     * The geo query has to be an inline literal, not a named parameter. The planner reads
     * the query object at plan time to decide the geo FTS index applies; hand it a
     * parameter and it silently falls back to a full PrimaryScan over the whole collection
     * instead (measured: 820ms vs 7ms), and no USE INDEX hint talks it out of that.
     * Inlining is safe here because lat/lon are range-checked finite doubles and distance
     * is regex-validated, so neither can carry a quote. Double.toString() is
     * locale-independent and always emits valid JSON.
     */
    private static String geoQuery(SearchCriteria criteria) {
        return "{\"location\":{\"lon\":%s,\"lat\":%s},\"distance\":\"%s\",\"field\":\"location\"}"
                .formatted(Double.toString(criteria.lon()), Double.toString(criteria.lat()),
                        criteria.distance());
    }

    /**
     * The indexes this query is built to go through. FTS indexes are certain - they are
     * pinned by the hint or, for geo, by the inlined query object. The GSI cases mirror
     * what the planner was observed to do: category is the leading column of the
     * composite index, rating alone needs its own index, and with neither predicate
     * there is nothing to scan but the primary index. Pass {@code explain=true} to have
     * the query service report the plan it actually chose instead of this.
     */
    private List<String> expectedIndexes(SearchCriteria criteria, List<String> ftsIndexes) {
        if (!ftsIndexes.isEmpty()) {
            return ftsIndexes;
        }
        boolean hasCategory = criteria.category() != null && !criteria.category().isBlank();
        boolean hasRating = criteria.minRating() != null || criteria.maxRating() != null;
        if (hasCategory) {
            return List.of(CouchbaseProvisioner.CATEGORY_RATING_INDEX);
        }
        if (hasRating) {
            return List.of(CouchbaseProvisioner.RATING_INDEX);
        }
        return List.of("#primary");
    }

    /** The scan operators the query service actually picked, as "Operator(index)". */
    private List<String> explain(String statement, JsonObject params) {
        try {
            QueryResult explained = cluster.query("EXPLAIN " + statement,
                    QueryOptions.queryOptions().parameters(params));
            List<String> scans = new ArrayList<>();
            collectScans(explained.rowsAsObject().getFirst().getObject("plan"), scans);
            return scans;
        } catch (RuntimeException ex) {
            log.warn("EXPLAIN failed for search query", ex);
            return List.of("explain failed: " + ex.getMessage());
        }
    }

    private static void collectScans(JsonObject node, List<String> scans) {
        if (node == null) {
            return;
        }
        String operator = node.getString("#operator");
        if (operator != null && (operator.contains("Scan") || operator.contains("Fts"))) {
            String index = node.getString("index");
            scans.add(index == null ? operator : operator + "(" + index + ")");
        }
        collectWithBindings(node, scans);
        for (String name : node.getNames()) {
            Object child = node.get(name);
            if (child instanceof JsonObject object) {
                collectScans(object, scans);
            } else if (child instanceof JsonArray array) {
                array.forEach(item -> {
                    if (item instanceof JsonObject object) {
                        collectScans(object, scans);
                    }
                });
            }
        }
    }

    /**
     * A {@code WITH} binding is not planned as a nested operator tree - the plan carries it
     * as the compiled subquery <em>expression</em>, so walking operators alone would report
     * a key-intersect query as a bare {@code KeyScan} and hide the two FTS scans that feed
     * it. The compiled text names the index it resolved to, so pull that out. It also shows
     * the search wrapped in {@code cover(...)}, i.e. answered from the index with no
     * document fetch - which is what makes collecting a thousand ids cost ~5ms.
     */
    private static void collectWithBindings(JsonObject node, List<String> scans) {
        if (!(node.get("bindings") instanceof JsonArray bindings)) {
            return;
        }
        bindings.forEach(binding -> {
            if (binding instanceof JsonObject object && object.getString("expr") != null) {
                Matcher matcher = SUBQUERY_INDEX.matcher(object.getString("expr"));
                while (matcher.find()) {
                    scans.add("SubquerySearch(" + matcher.group(1) + ")");
                }
            }
        });
    }

    /** Full document by id, including the fields the search projection leaves out. */
    public Optional<Map<String, Object>> findById(String id) {
        QueryResult result = cluster.query(
                "SELECT META(p).id AS id, p.* FROM " + properties.keyspace() + " AS p WHERE META(p).id = $id",
                QueryOptions.queryOptions().parameters(JsonObject.create().put("id", id)));
        // JsonObject is not a java.util.Map, so hand Jackson a plain map to serialize.
        return result.rowsAsObject().stream().findFirst().map(JsonObject::toMap);
    }

    /**
     * Without a hint the planner happily builds an IntersectScan over the FTS indexes
     * <em>and</em> the category/rating GSI - and then SEARCH_SCORE() comes back MISSING
     * for the rows the GSI contributed (measured on 8.0.2: 12 to 50 of 50 rows across five
     * text searches combined with category and rating filters, and not stable enough to
     * predict - the same query gave 50, 50, 50, 40 over four runs). Pinning the scan to the
     * FTS indexes keeps the scores intact, and leaves category/rating as post-filters. Only worth
     * doing when a text search actually ran, since that is the only case with a score;
     * a pure category/rating query is left alone so it can use the GSI.
     */
    private String indexHint(SearchCriteria criteria, List<String> ftsIndexes) {
        if (!criteria.hasAnyText() || ftsIndexes.isEmpty()) {
            return "";
        }
        return ftsIndexes.stream()
                .map(index -> index + " USING FTS")
                .collect(Collectors.joining(", ", " USE INDEX (", ")"));
    }

    private String orderBy(SearchCriteria criteria) {
        // Sorting by score only means anything when an FTS search actually ran.
        SearchCriteria.SortBy sort = criteria.sort();
        if (sort == SearchCriteria.SortBy.SCORE && !criteria.hasAnyText()) {
            sort = SearchCriteria.SortBy.RATING;
        }
        return switch (sort) {
            case SCORE -> "SEARCH_SCORE(p." + TEXT_OUT + ") DESC";
            case RATING -> "p.rating DESC";
            case NAME -> "p.name ASC";
        };
    }

    private static PlaceHit toHit(JsonObject row) {
        return new PlaceHit(
                row.getString("id"),
                row.getString("name"),
                row.getString("category"),
                toStringList(row.getArray("tags")),
                toAddress(row.getObject("address")),
                toGeoPoint(row.getObject("location")),
                row.getString("phone"),
                row.getString("website"),
                toDouble(row, "rating"),
                toInteger(row, "reviewCount"),
                row.getObject("attributes") == null ? null : row.getObject("attributes").toMap(),
                toDouble(row, "score"));
    }

    private static List<String> toStringList(JsonArray array) {
        if (array == null) {
            return null;
        }
        return array.toList().stream().map(String::valueOf).toList();
    }

    private static Address toAddress(JsonObject o) {
        if (o == null) {
            return null;
        }
        return new Address(o.getString("street"), o.getString("city"), o.getString("region"),
                o.getString("postalCode"), o.getString("country"));
    }

    private static GeoPoint toGeoPoint(JsonObject o) {
        if (o == null) {
            return null;
        }
        return new GeoPoint(o.getDouble("lon"), o.getDouble("lat"));
    }

    private static Double toDouble(JsonObject o, String field) {
        Object value = o.get(field);
        return (value instanceof Number n) ? n.doubleValue() : null;
    }

    private static Integer toInteger(JsonObject o, String field) {
        Object value = o.get(field);
        return (value instanceof Number n) ? n.intValue() : null;
    }
}
