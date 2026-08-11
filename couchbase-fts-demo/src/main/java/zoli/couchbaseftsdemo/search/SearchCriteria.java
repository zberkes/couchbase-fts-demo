package zoli.couchbaseftsdemo.search;

import java.util.List;

public record SearchCriteria(
        String q,
        boolean matchAll,
        boolean includeAttributes,
        QueryType queryType,
        List<FieldQuery> fieldQueries,
        String category,
        Double minRating,
        Double maxRating,
        Double lat,
        Double lon,
        String distance,
        SortBy sort,
        int limit,
        int offset,
        boolean explain) {

    public SearchCriteria {
        fieldQueries = fieldQueries == null ? List.of() : List.copyOf(fieldQueries);
    }

    public boolean hasText() {
        return q != null && !q.isBlank();
    }

    public boolean hasFieldQueries() {
        return !fieldQueries.isEmpty();
    }

    /** Either kind of FTS text search - plain {@code q} or field-scoped. */
    public boolean hasAnyText() {
        return hasText() || hasFieldQueries();
    }

    public boolean hasGeo() {
        return lat != null && lon != null;
    }

    /** One field-path / query-text / comparison-mode triple for the POST field-scoped
     * search, e.g. field {@code attributes.amenities.wifi}, query {@code "free"}, type
     * {@code MATCH}. */
    public record FieldQuery(String field, String query, QueryType type) {
    }

    public enum SortBy {
        SCORE,
        RATING,
        NAME
    }

    /**
     * The FTS comparison mode for a text or field-scoped query - see
     * {@link PlaceSearchService#queryFor}. {@code MATCH} and {@code MATCH_PHRASE} run the
     * field's analyzer over the query text, same as the indexed content; {@code TERM},
     * {@code PREFIX}, {@code WILDCARD}, {@code REGEXP} and {@code FUZZY} compare directly
     * against the raw indexed terms - which are lowercased (the standard analyzer), so an
     * upper-case query against one of these will not match. {@code FUZZY} is a term query
     * with a bounded edit distance (a Levenshtein automaton enumerates and OR-combines
     * matching raw terms), not an analyzed variant of {@code MATCH} - see
     * docs/n1ql-fts-queries.md §4b. It also currently returns no rows through this API at
     * all once a KV {@code Fetch} is involved - a measured Couchbase 8.0.0 defect, not
     * something wrong with this query object; see docs/n1ql-fts-queries.md §4c.
     */
    public enum QueryType {
        MATCH,
        MATCH_PHRASE,
        TERM,
        PREFIX,
        WILDCARD,
        REGEXP,
        FUZZY
    }
}
