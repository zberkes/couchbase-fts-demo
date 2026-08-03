package zoli.couchbaseftsdemo.search;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/places")
public class PlaceSearchController {

    /** Distance units accepted by Couchbase FTS geo queries. */
    private static final Pattern DISTANCE = Pattern.compile("\\d+(\\.\\d+)?(mm|cm|in|yd|ft|km|mi|m)");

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

        return searchService.search(new SearchCriteria(q, matchAll, category, minRating, maxRating,
                lat, lon, distance, sortBy, effectiveLimit, offset, explain));
    }

    @GetMapping("/{id}")
    public Map<String, Object> byId(@PathVariable String id) {
        return searchService.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No place with id " + id));
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
