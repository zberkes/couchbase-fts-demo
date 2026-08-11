package zoli.couchbaseftsdemo.search;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/places")
public class PlaceSearchController {

    /** Distance units accepted by Couchbase FTS geo queries. */
    private static final Pattern DISTANCE = Pattern.compile("\\d+(\\.\\d+)?(mm|cm|in|yd|ft|km|mi|m)");

    /**
     * Dot-separated field paths, e.g. {@code attributes.amenities.wifi} or
     * {@code description}. This is a UX check, not a security boundary: both the field
     * path and the query text end up as values inside a JsonObject bound as a single N1QL
     * parameter (never concatenated into statement text or FTS-query JSON text), so there
     * is nothing here for either to inject into - unlike SearchProperties' identifiers,
     * which really are interpolated into statement text. There is deliberately no
     * allowlist: any mapped text field, existing or under attributes.*, is meant to be
     * queryable this way.
     */
    private static final Pattern FIELD_PATH = Pattern.compile("[A-Za-z][A-Za-z0-9]*(\\.[A-Za-z][A-Za-z0-9]*)*");

    private static final String QUERY_TYPE_OPTIONS =
            "match, match_phrase, term, prefix, wildcard, regexp, fuzzy";

    private final PlaceSearchService searchService;
    private final SearchProperties properties;

    public PlaceSearchController(PlaceSearchService searchService, SearchProperties properties) {
        this.searchService = searchService;
        this.properties = properties;
    }

    @GetMapping("/search")
    public SearchResponse search(
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "false") boolean matchAll,
            @RequestParam(defaultValue = "false") boolean includeAttributes,
            @RequestParam(defaultValue = "match") String queryType,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) Double minRating,
            @RequestParam(required = false) Double maxRating,
            @RequestParam(required = false) Double lat,
            @RequestParam(required = false) Double lon,
            @RequestParam(defaultValue = "10km") String distance,
            @RequestParam(defaultValue = "score") String sort,
            @RequestParam(required = false) Integer limit,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "false") boolean explain) {

        if ((lat == null) != (lon == null)) {
            throw badRequest("lat and lon must be supplied together");
        }
        // NaN fails every comparison, so it would slip through the range checks below
        // and end up inlined into the statement - reject it explicitly first.
        if (lat != null && (!Double.isFinite(lat) || !Double.isFinite(lon))) {
            throw badRequest("lat and lon must be finite numbers");
        }
        if (lat != null && (lat < -90 || lat > 90)) {
            throw badRequest("lat must be between -90 and 90");
        }
        if (lon != null && (lon < -180 || lon > 180)) {
            throw badRequest("lon must be between -180 and 180");
        }
        if (lat != null && !DISTANCE.matcher(distance).matches()) {
            throw badRequest("distance must be a number followed by mm, cm, in, yd, ft, m, km or mi (e.g. 10km)");
        }

        SearchCriteria.QueryType parsedQueryType = parseQueryType(queryType, "queryType");
        ValidatedScalars scalars = validateScalars(minRating, maxRating, sort, limit, offset);

        return searchService.search(new SearchCriteria(q, matchAll, includeAttributes, parsedQueryType,
                List.of(), category, minRating, maxRating,
                lat, lon, distance, scalars.sort(), scalars.limit(), offset, explain));
    }

    /**
     * Field-scoped search: several independent {field, query, queryType} triples, each
     * matched against its own exact FTS field path with its own comparison mode and ANDed
     * together - the way to search inside {@code attributes.*} (never reachable through
     * plain {@code q} on the GET endpoint unless {@code includeAttributes=true}, see
     * PlaceSearchService.TEXT_SEARCH_FIELDS), or to pin any other text field explicitly.
     * No geo support in this endpoint: every field query already targets its own field, so
     * there is no need for the GET endpoint's text+geo combination, and adding it would
     * require generalising the key-intersect path for no confirmed need.
     */
    @PostMapping("/search")
    public SearchResponse searchByFields(@RequestBody FieldSearchRequest request) {
        if (request.fieldQueries() == null || request.fieldQueries().isEmpty()) {
            throw badRequest("fieldQueries must contain at least one entry");
        }
        List<SearchCriteria.FieldQuery> fieldQueries = request.fieldQueries().stream()
                .map(fq -> {
                    if (fq.field() == null || !FIELD_PATH.matcher(fq.field()).matches()) {
                        throw badRequest("invalid field path: " + fq.field());
                    }
                    if (fq.query() == null || fq.query().isBlank()) {
                        throw badRequest("query must not be blank for field " + fq.field());
                    }
                    SearchCriteria.QueryType type = parseQueryType(fq.queryType(),
                            "queryType for field " + fq.field());
                    return new SearchCriteria.FieldQuery(fq.field(), fq.query(), type);
                })
                .toList();

        Double minRating = request.minRating();
        Double maxRating = request.maxRating();
        String sort = request.sort() == null ? "score" : request.sort();
        int offset = request.offset() == null ? 0 : request.offset();
        boolean explain = request.explain() != null && request.explain();
        ValidatedScalars scalars = validateScalars(minRating, maxRating, sort, request.limit(), offset);

        return searchService.search(new SearchCriteria(null, false, false, SearchCriteria.QueryType.MATCH,
                fieldQueries, request.category(), minRating, maxRating, null, null, "10km",
                scalars.sort(), scalars.limit(), offset, explain));
    }

    @GetMapping("/{id}")
    public Map<String, Object> byId(@PathVariable String id) {
        return searchService.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No place with id " + id));
    }

    /** category/rating/sort/limit/offset validation shared by both search endpoints. */
    private ValidatedScalars validateScalars(Double minRating, Double maxRating, String sort,
            Integer limit, int offset) {
        if (minRating != null && maxRating != null && minRating > maxRating) {
            throw badRequest("minRating must not be greater than maxRating");
        }
        if (offset < 0) {
            throw badRequest("offset must not be negative");
        }

        SearchCriteria.SortBy sortBy;
        try {
            sortBy = SearchCriteria.SortBy.valueOf(sort.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw badRequest("sort must be one of: score, rating, name");
        }

        int effectiveLimit = (limit == null) ? properties.defaultLimit() : limit;
        if (effectiveLimit <= 0) {
            throw badRequest("limit must be positive");
        }
        effectiveLimit = Math.min(effectiveLimit, properties.maxLimit());

        return new ValidatedScalars(sortBy, effectiveLimit);
    }

    /** {@code null} defaults to {@code MATCH} - used for the POST endpoint's per-field
     * queryType, which is optional. The GET endpoint always passes a non-null value
     * (its own {@code @RequestParam} default is the string {@code "match"}). */
    private static SearchCriteria.QueryType parseQueryType(String raw, String context) {
        if (raw == null) {
            return SearchCriteria.QueryType.MATCH;
        }
        try {
            return SearchCriteria.QueryType.valueOf(raw.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw badRequest(context + " must be one of: " + QUERY_TYPE_OPTIONS);
        }
    }

    private record ValidatedScalars(SearchCriteria.SortBy sort, int limit) {
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
