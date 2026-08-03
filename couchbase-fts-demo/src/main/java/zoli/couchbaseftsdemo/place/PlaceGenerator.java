package zoli.couchbaseftsdemo.place;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import net.datafaker.Faker;

/**
 * Generates random but realistic-looking {@link Place} documents. Locations are
 * jittered around a fixed set of real city centers so that FTS geo-distance
 * queries against the generated data return meaningful, clustered results.
 */
public class PlaceGenerator {

    private record CityAnchor(String city, String country, double lat, double lon) {
    }

    private static final List<CityAnchor> CITY_ANCHORS = List.of(
            new CityAnchor("Budapest", "Hungary", 47.4979, 19.0402),
            new CityAnchor("Vienna", "Austria", 48.2082, 16.3738),
            new CityAnchor("Berlin", "Germany", 52.5200, 13.4050),
            new CityAnchor("Paris", "France", 48.8566, 2.3522),
            new CityAnchor("London", "United Kingdom", 51.5074, -0.1278),
            new CityAnchor("Madrid", "Spain", 40.4168, -3.7038),
            new CityAnchor("Rome", "Italy", 41.9028, 12.4964),
            new CityAnchor("Amsterdam", "Netherlands", 52.3676, 4.9041),
            new CityAnchor("Prague", "Czech Republic", 50.0755, 14.4378),
            new CityAnchor("Warsaw", "Poland", 52.2297, 21.0122),
            new CityAnchor("New York", "United States", 40.7128, -74.0060),
            new CityAnchor("San Francisco", "United States", 37.7749, -122.4194),
            new CityAnchor("Chicago", "United States", 41.8781, -87.6298),
            new CityAnchor("Toronto", "Canada", 43.6532, -79.3832),
            new CityAnchor("Tokyo", "Japan", 35.6762, 139.6503),
            new CityAnchor("Sydney", "Australia", -33.8688, 151.2093),
            new CityAnchor("Singapore", "Singapore", 1.3521, 103.8198),
            new CityAnchor("Dubai", "United Arab Emirates", 25.2048, 55.2708),
            new CityAnchor("Sao Paulo", "Brazil", -23.5505, -46.6333),
            new CityAnchor("Cape Town", "South Africa", -33.9249, 18.4241));

    private static final List<String> CATEGORIES = List.of(
            "Restaurant", "Cafe", "Bakery", "Bar", "Hotel", "Museum", "Bookstore",
            "Gym", "Spa", "Cinema", "Library", "Supermarket", "Pharmacy", "Bike Shop",
            "Art Gallery", "Coworking Space", "Brewery", "Farmers Market", "Garden Center",
            "Yoga Studio");

    private static final List<String> TAG_POOL = List.of(
            "family-friendly", "outdoor-seating", "free-wifi", "pet-friendly", "open-24-7",
            "delivery", "takeaway", "vegan-options", "live-music", "parking-available",
            "wheelchair-accessible", "reservations-required", "budget-friendly", "luxury",
            "romantic", "quiet", "group-friendly", "late-night", "breakfast", "brunch");

    private final Faker faker = new Faker();
    private final Random random = new Random();

    public List<Place> generate(int count) {
        List<Place> places = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            places.add(generateOne());
        }
        return places;
    }

    private Place generateOne() {
        CityAnchor anchor = CITY_ANCHORS.get(random.nextInt(CITY_ANCHORS.size()));
        String category = CATEGORIES.get(random.nextInt(CATEGORIES.size()));
        int reviewCount = 6 + random.nextInt(9);

        Place place = new Place();
        place.setId(UUID.randomUUID().toString());
        place.setName(faker.company().name() + " " + category);
        place.setCategory(category);
        place.setDescription(String.join("\n\n", faker.lorem().paragraphs(9 + random.nextInt(4))));
        place.setTags(pickTags());
        place.setAddress(generateAddress(anchor));
        place.setLocation(jitter(anchor));
        place.setPhone(faker.phoneNumber().phoneNumber());
        place.setWebsite("https://www." + faker.internet().domainName());
        place.setRating(Math.round((1 + random.nextDouble() * 4) * 10.0) / 10.0);
        place.setReviewCount(reviewCount);
        place.setReviews(generateReviews(reviewCount));
        place.setCreatedAt(Instant.now().minusSeconds(random.nextInt(60 * 60 * 24 * 365 * 3)));
        return place;
    }

    private List<String> pickTags() {
        List<String> pool = new ArrayList<>(TAG_POOL);
        Collections.shuffle(pool, random);
        int n = 2 + random.nextInt(4);
        return new ArrayList<>(pool.subList(0, n));
    }

    private Address generateAddress(CityAnchor anchor) {
        return new Address(
                faker.address().streetAddress(),
                anchor.city(),
                faker.address().state(),
                faker.address().zipCode(),
                anchor.country());
    }

    private GeoPoint jitter(CityAnchor anchor) {
        double latOffset = (random.nextDouble() - 0.5) * 0.3;
        double lonOffset = (random.nextDouble() - 0.5) * 0.3;
        return new GeoPoint(anchor.lon() + lonOffset, anchor.lat() + latOffset);
    }

    private List<Review> generateReviews(int count) {
        List<Review> reviews = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            reviews.add(new Review(
                    faker.name().fullName(),
                    1 + random.nextInt(5),
                    faker.lorem().paragraph(5)));
        }
        return reviews;
    }
}
