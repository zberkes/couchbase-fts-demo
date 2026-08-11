package zoli.couchbaseftsdemo.search;

import java.util.List;

public record SearchCriteria(
        String q,
        boolean matchAll,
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

    /** One field-path / query-text pair for the POST field-scoped search, e.g. field
     * {@code attributes.amenities.wifi}, query {@code "free"}. */
    public record FieldQuery(String field, String query) {
    }

    public enum SortBy {
        SCORE,
        RATING,
        NAME
    }
}
