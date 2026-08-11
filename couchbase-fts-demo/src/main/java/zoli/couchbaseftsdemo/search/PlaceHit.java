package zoli.couchbaseftsdemo.search;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;

import zoli.couchbaseftsdemo.place.Address;
import zoli.couchbaseftsdemo.place.GeoPoint;

/**
 * A single search result. The bulky fields of the stored document (description,
 * reviews) are intentionally left out of list results - fetch a place by id to
 * get the full document.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PlaceHit(
        String id,
        String name,
        String category,
        List<String> tags,
        Address address,
        GeoPoint location,
        String phone,
        String website,
        Double rating,
        Integer reviewCount,
        Map<String, Object> attributes,
        Double score) {
}
