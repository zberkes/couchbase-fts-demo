package zoli.couchbaseftsdemo.place;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.springframework.data.annotation.Id;
import org.springframework.data.couchbase.core.mapping.Document;
import org.springframework.data.couchbase.core.mapping.Field;
import org.springframework.data.couchbase.repository.Collection;
import org.springframework.data.couchbase.repository.Scope;

import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A point of interest (restaurant, shop, hotel, ...). name/category/description/
 * tags/address/reviews are free text for FTS; location is a geopoint for FTS geo
 * queries. attributes is a freeform, up-to-3-level-deep, string-leaved map (keys not
 * fixed in advance) indexed via a dynamic FTS mapping and searchable only by exact
 * field path through {@code POST /api/places/search} - see PlaceSearchService.
 */
@Data
@NoArgsConstructor
@Document
@Scope("app")
@Collection("documents")
public class Place {

    @Id
    private String id;

    @Field
    private String name;

    @Field
    private String category;

    @Field
    private String description;

    @Field
    private List<String> tags;

    @Field
    private Address address;

    @Field
    private GeoPoint location;

    @Field
    private String phone;

    @Field
    private String website;

    @Field
    private double rating;

    @Field
    private int reviewCount;

    @Field
    private List<Review> reviews;

    @Field
    private Map<String, Object> attributes;

    @Field
    private Instant createdAt;
}
