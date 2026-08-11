package zoli.couchbaseftsdemo.search;

import java.util.List;

/**
 * Request body for {@code POST /api/places/search}: one or more independent field-scoped
 * queries (e.g. field {@code attributes.amenities.wifi}, query {@code "free"}), plus the
 * same scalar/sort/paging options the GET endpoint accepts. No {@code q}/geo here - see
 * {@link PlaceSearchController#searchByFields}.
 */
public record FieldSearchRequest(
        List<FieldQuery> fieldQueries,
        String category,
        Double minRating,
        Double maxRating,
        String sort,
        Integer limit,
        Integer offset,
        Boolean explain) {

    /** {@code queryType} is optional (defaults to {@code match}) - one of match,
     * match_phrase, term, prefix, wildcard, regexp, fuzzy; see SearchCriteria.QueryType. */
    public record FieldQuery(String field, String query, String queryType) {
    }
}
