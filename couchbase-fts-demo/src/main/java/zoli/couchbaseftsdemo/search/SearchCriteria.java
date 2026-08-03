package zoli.couchbaseftsdemo.search;

public record SearchCriteria(
        String q,
        boolean matchAll,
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

    public boolean hasText() {
        return q != null && !q.isBlank();
    }

    public boolean hasGeo() {
        return lat != null && lon != null;
    }

    public enum SortBy {
        SCORE,
        RATING,
        NAME
    }
}
