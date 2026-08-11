package zoli.couchbaseftsdemo.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.couchbase.BucketDefinition;
import org.testcontainers.couchbase.CouchbaseContainer;
import org.testcontainers.couchbase.CouchbaseService;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.couchbase.client.java.Cluster;
import com.couchbase.client.java.manager.search.SearchIndex;

import zoli.couchbaseftsdemo.place.Address;
import zoli.couchbaseftsdemo.place.GeoPoint;
import zoli.couchbaseftsdemo.place.Place;
import zoli.couchbaseftsdemo.place.PlaceRepository;

/**
 * End-to-end against a throwaway Couchbase, on a small dataset so FTS indexing finishes in
 * seconds. The container hands out nothing but an empty bucket, so this also covers
 * {@code CouchbaseProvisioner} building the scope, collection and every index from scratch.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.seed.target-count=" + PlaceSearchIntegrationTest.DOCUMENT_COUNT,
        "app.seed.batch-size=100",
        // Not the default (which is whatever the JSON files say), so that the override
        // path is exercised: on a cluster where only some nodes run the search service,
        // partitions are the only thing that spreads an index over them. Two partitions
        // are legal on this single node and land on it together.
        "app.provision.fts.index-partitions=" + PlaceSearchIntegrationTest.INDEX_PARTITIONS
})
@Testcontainers
class PlaceSearchIntegrationTest {

    // Big enough that intersecting a text term, a radius and a category still
    // leaves rows to assert on: 20 cities x 20 categories divides fast.
    static final int DOCUMENT_COUNT = 1_000;

    static final int INDEX_PARTITIONS = 2;

    @Container
    static final CouchbaseContainer COUCHBASE = new CouchbaseContainer(
            DockerImageName.parse("couchbase/server:8.0.0"))
            .withCredentials("admin", "password123")
            .withBucket(new BucketDefinition("demo").withQuota(256).withPrimaryIndex(false))
            .withEnabledServices(CouchbaseService.KV, CouchbaseService.QUERY,
                    CouchbaseService.INDEX, CouchbaseService.SEARCH)
            .withServiceQuota(CouchbaseService.SEARCH, 512)
            .withStartupTimeout(Duration.ofMinutes(5));

    @DynamicPropertySource
    static void couchbaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.couchbase.connection-string", COUCHBASE::getConnectionString);
        registry.add("spring.couchbase.username", COUCHBASE::getUsername);
        registry.add("spring.couchbase.password", COUCHBASE::getPassword);
    }

    @LocalServerPort
    private int port;

    @Autowired
    private Cluster cluster;

    @Autowired
    private PlaceRepository repository;

    private SearchApiClient api;

    /** Ids of fixture documents saved by {@link #saveFixture}, removed after each test so
     * the seeded {@link #DOCUMENT_COUNT} invariant holds regardless of test order. */
    private final List<String> fixtureIds = new ArrayList<>();

    @AfterEach
    void cleanUpFixtures() {
        fixtureIds.forEach(repository::deleteById);
        fixtureIds.clear();
    }

    /**
     * Provisioning and seeding are done by the time the context is up, but FTS ingests
     * asynchronously - every search assertion below depends on it having caught up.
     */
    @BeforeEach
    void awaitFullyIndexed() {
        api = new SearchApiClient(port);
        Awaitility.await("FTS indexes catch up with the seeded documents")
                .atMost(Duration.ofMinutes(3))
                .pollInterval(Duration.ofSeconds(2))
                .until(() -> cluster.searchIndexes().getIndexedDocumentsCount("places_text_idx") >= DOCUMENT_COUNT
                        && cluster.searchIndexes().getIndexedDocumentsCount("places_geo_idx") >= DOCUMENT_COUNT
                        && cluster.searchIndexes().getIndexedDocumentsCount("places_combined_idx") >= DOCUMENT_COUNT);
    }

    @Test
    @DisplayName("provisions scope, collection and every index from a bare bucket")
    void provisionsEverything() {
        Set<String> ftsIndexes = cluster.searchIndexes().getAllIndexes().stream()
                .map(SearchIndex::name)
                .collect(Collectors.toSet());
        assertThat(ftsIndexes).contains("places_text_idx", "places_geo_idx", "places_combined_idx");

        List<String> gsi = cluster
                .query("SELECT RAW name FROM system:indexes WHERE keyspace_id = 'documents'")
                .rowsAs(String.class);
        assertThat(gsi).contains("#primary", "idx_places_category_rating", "idx_places_rating");
    }

    @Test
    @DisplayName("FTS indexes are created with the configured partition count")
    void ftsPlanParamsAreApplied() {
        // The definitions ship with one partition; app.provision.fts.index-partitions
        // overrode it above. Getting this wrong on a real cluster is invisible until you
        // notice one search node carrying every index on its own.
        assertThat(cluster.searchIndexes().getAllIndexes())
                .filteredOn(index -> index.name().startsWith("places_"))
                .isNotEmpty()
                .allSatisfy(index -> assertThat(index.planParams())
                        .containsEntry("indexPartitions", INDEX_PARTITIONS));
    }

    @Test
    @DisplayName("seeds the configured number of documents")
    void seedsDocuments() {
        assertThat(documentCount()).isEqualTo(DOCUMENT_COUNT);
    }

    @Test
    @DisplayName("full text search hits the FTS index and scores every row")
    void textSearch() {
        SearchResponse response = api.search("q=cafe&limit=20&explain=true");

        assertThat(response.results()).isNotEmpty();
        assertThat(response.expectedIndexes()).containsExactly("places_text_idx");
        assertThat(response.plan()).anyMatch(step -> step.contains("IndexFtsSearch(places_text_idx)"));
        assertThat(response.results()).allSatisfy(hit -> assertThat(hit.score()).isNotNull());
    }

    @Test
    @DisplayName("scores stay populated when N1QL filters are added")
    void textSearchWithFiltersKeepsScores() {
        SearchResponse response = api.search("q=cafe&category=Cafe&minRating=2&limit=20&explain=true");

        // The USE INDEX hint must keep the GSI out of the intersect, or scores go missing.
        assertThat(response.plan()).noneMatch(step -> step.contains("idx_places_category_rating"));
        assertThat(response.results()).allSatisfy(hit -> {
            assertThat(hit.score()).isNotNull();
            assertThat(hit.category()).isEqualTo("Cafe");
            assertThat(hit.rating()).isGreaterThanOrEqualTo(2.0);
        });
    }

    @Test
    @DisplayName("geo search returns only places inside the radius")
    void geoSearch() {
        // Budapest is one of the generator's anchors; points scatter +-0.15 degrees around it.
        SearchResponse response = api.search("lat=47.4979&lon=19.0402&distance=25km&limit=100&explain=true");

        assertThat(response.results()).isNotEmpty();
        assertThat(response.expectedIndexes()).containsExactly("places_geo_idx");
        assertThat(response.plan()).anyMatch(step -> step.contains("IndexFtsSearch(places_geo_idx)"));
        assertThat(response.results())
                .allSatisfy(hit -> assertThat(hit.address().getCity()).isEqualTo("Budapest"));
    }

    @Test
    @DisplayName("a tighter radius returns strictly fewer places")
    void geoRadiusDiscriminates() {
        int wide = api.search("lat=47.4979&lon=19.0402&distance=25km&limit=100").count();
        int narrow = api.search("lat=47.4979&lon=19.0402&distance=1km&limit=100").count();

        assertThat(wide).isPositive();
        assertThat(narrow).isLessThan(wide);
    }

    @Test
    @DisplayName("category and rating filters are served by GSI, not by a primary scan")
    void n1qlFiltersUseTheirIndexes() {
        SearchResponse byCategory = api.search("category=Museum&limit=20&explain=true");
        assertThat(byCategory.expectedIndexes()).containsExactly("idx_places_category_rating");
        assertThat(byCategory.plan()).anyMatch(step -> step.contains("idx_places_category_rating"));
        assertThat(byCategory.results()).allSatisfy(hit -> assertThat(hit.category()).isEqualTo("Museum"));

        // rating is the second column of the composite index, so it needs one of its own
        SearchResponse byRating = api.search("minRating=4.5&limit=20&explain=true");
        assertThat(byRating.expectedIndexes()).containsExactly("idx_places_rating");
        assertThat(byRating.plan()).anyMatch(step -> step.contains("idx_places_rating"));
        assertThat(byRating.results())
                .allSatisfy(hit -> assertThat(hit.rating()).isGreaterThanOrEqualTo(4.5));
    }

    @Test
    @DisplayName("text and geo together become one scan of the combined index")
    void allFourFiltersTogether() {
        // A wide radius keeps rows in the result without narrowing it to nothing on
        // this small dataset.
        String query = "q=cafe&lat=47.4979&lon=19.0402&distance=3000km&category=Cafe&limit=50";
        SearchResponse response = api.search(query + "&explain=true");

        // One SEARCH() with a conjuncts query, not two intersecting scans: that is what
        // keeps this off the Fetch-then-re-verify path (measured on 20k docs: 30ms
        // against 510ms) and what makes the score below reliable on a first execution.
        assertThat(response.expectedIndexes()).containsExactly("places_combined_idx");
        assertThat(response.plan())
                .anyMatch(step -> step.contains("IndexFtsSearch(places_combined_idx)"))
                .noneMatch(step -> step.contains("IntersectScan"));
        assertThat(response.results()).isNotEmpty();
        assertThat(response.results()).allSatisfy(hit -> {
            assertThat(hit.category()).isEqualTo("Cafe");
            assertThat(hit.score()).isNotNull();
        });
    }

    @Test
    @DisplayName("without a score sort, text and geo become two intersected id lists")
    void textAndGeoWithoutScoreIntersectIds() {
        // No limit in the base query: the id-set comparison below only holds while the
        // whole result set fits inside one page, so the limit is set once, per call.
        String query = "q=cafe&lat=47.4979&lon=19.0402&distance=3000km&category=Cafe";
        SearchResponse response = api.search(query + "&sort=rating&limit=50&explain=true");

        // Each SEARCH() alone in a subquery, intersected by id: no scan re-checks the
        // documents, and only the survivors are fetched (measured on 20k docs: 13ms
        // against 30ms through the combined index).
        assertThat(response.expectedIndexes())
                .containsExactly("places_text_idx", "places_geo_idx");
        assertThat(response.plan())
                .anyMatch(step -> step.contains("SubquerySearch(places_text_idx)"))
                .anyMatch(step -> step.contains("SubquerySearch(places_geo_idx)"))
                .anyMatch(step -> step.contains("KeyScan"))
                .noneMatch(step -> step.contains("IntersectScan"));
        assertThat(response.results()).isNotEmpty();
        assertThat(response.results()).allSatisfy(hit -> {
            assertThat(hit.category()).isEqualTo("Cafe");
            // The search sits in a subquery, so there is nothing left to score by.
            assertThat(hit.score()).isNull();
        });
        assertThat(response.results()).isSortedAccordingTo(
                (a, b) -> Double.compare(b.rating(), a.rating()));

        // Same documents either way - only the ordering and the score differ.
        SearchResponse byRating = api.search(query + "&sort=rating&limit=100");
        assertThat(byRating.count()).as("result set outgrew the page - comparison invalid")
                .isLessThan(100);
        assertThat(ids(byRating)).isEqualTo(ids(api.search(query + "&limit=100")));
    }

    private static Set<String> ids(SearchResponse response) {
        return response.results().stream().map(PlaceHit::id).collect(Collectors.toSet());
    }

    @Test
    @DisplayName("paging returns disjoint pages")
    void paging() {
        List<String> first = api.search("sort=name&limit=5&offset=0").results()
                .stream().map(PlaceHit::id).toList();
        List<String> second = api.search("sort=name&limit=5&offset=5").results()
                .stream().map(PlaceHit::id).toList();

        assertThat(first).hasSize(5);
        assertThat(first).doesNotContainAnyElementsOf(second);
    }

    @Test
    @DisplayName("a place can be fetched by id with the fields the search omits")
    void fetchById() {
        PlaceHit hit = api.search("limit=1").results().getFirst();

        assertThat(api.byId(hit.id()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(api.byId(hit.id()).getBody()).containsKeys("description", "reviews", "location");
        assertThat(api.byId("does-not-exist").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @DisplayName("invalid parameters are rejected instead of reaching the query")
    void validation() {
        assertThat(api.statusOf("lat=47.5")).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(api.statusOf("lat=99&lon=19")).isEqualTo(HttpStatus.BAD_REQUEST);
        // NaN fails every comparison, so it would slip past the range checks
        assertThat(api.statusOf("lat=NaN&lon=19")).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(api.statusOf("lat=47.5&lon=19&distance=10parsec")).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(api.statusOf("minRating=5&maxRating=1")).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(api.statusOf("sort=banana")).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(api.statusOf("offset=-1")).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(api.statusOf("limit=0")).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    @DisplayName("limit is capped at the configured maximum")
    void limitIsCapped() {
        assertThat(api.search("limit=100000").limit()).isEqualTo(100);
    }

    @Test
    @DisplayName("hostile search terms are treated as text, not as query syntax")
    void searchTermIsNotInterpreted() {
        List<String> probes = List.of(
                "\" OR 1=1 --",
                "'; DROP COLLECTION documents; --",
                "{\"match\":\"x\"}} AND SEARCH(p,{\"match\":\"y\"})",
                "cafe\" }, {\"index\":\"places_geo_idx\"}) OR (1=1");

        for (String probe : probes) {
            assertThat(api.searchFor(probe)).as("probe %s", probe).isNotNull();
        }
        assertThat(documentCount()).isEqualTo(DOCUMENT_COUNT);
    }

    private long documentCount() {
        return cluster.query("SELECT RAW COUNT(*) FROM `demo`.`app`.`documents`")
                .rowsAs(Long.class).getFirst();
    }

    @Test
    @DisplayName("plain q never matches inside attributes, even when the term is genuinely indexed")
    void textSearchExcludesAttributes() {
        Place fixture = saveFixture("Attribute Exclusion Fixture",
                Map.of("amenities", Map.of("wifi", "onlyfixturetoken")));
        awaitIndexedByField("attributes.amenities.wifi", "onlyfixturetoken", fixture.getId());

        SearchResponse response = api.search("q=onlyfixturetoken&explain=true");

        assertThat(response.results()).noneMatch(hit -> hit.id().equals(fixture.getId()));
    }

    @Test
    @DisplayName("POST field-scoped search matches an exact attributes path")
    void fieldScopedSearchMatchesAttributePath() {
        Place fixture = saveFixture("Field Scoped Match Fixture",
                Map.of("amenities", Map.of("wifi", "onlyfixturewifitoken")));
        awaitIndexedByField("attributes.amenities.wifi", "onlyfixturewifitoken", fixture.getId());

        SearchResponse response = api.searchByFields(Map.of(
                "fieldQueries", List.of(Map.of("field", "attributes.amenities.wifi", "query", "onlyfixturewifitoken")),
                "explain", true));

        assertThat(response.plan()).anyMatch(step -> step.contains("IndexFtsSearch(places_text_idx)"));
        assertThat(response.results()).anyMatch(hit -> hit.id().equals(fixture.getId()));
        assertThat(response.results()).allSatisfy(hit -> assertThat(hit.attributes()).isNotNull());
    }

    @Test
    @DisplayName("field-scoped conjuncts do not cross-match values from different paths")
    void fieldScopedSearchDoesNotCrossMatchPaths() {
        Place fixtureA = saveFixture("Cross Match Fixture A", amenities("wifitokena", "parkingtokena"));
        Place fixtureB = saveFixture("Cross Match Fixture B", amenities("wifitokenb", "parkingtokenb"));
        // Both fixtures index concurrently on the server side - wait for both in one poll
        // loop instead of two sequential waits, which would double the wall-clock budget
        // for no reason.
        Awaitility.await("both cross-match fixtures indexed")
                .atMost(Duration.ofSeconds(90))
                .pollInterval(Duration.ofSeconds(2))
                .until(() -> isIndexedByField("attributes.amenities.wifi", "wifitokena", fixtureA.getId())
                        && isIndexedByField("attributes.amenities.wifi", "wifitokenb", fixtureB.getId()));

        // Mixed combination: A's wifi value with B's parking type. Matches neither fixture -
        // this is the case a flattened {path, value} array could get wrong (Rule 4a).
        SearchResponse mixed = api.searchByFields(Map.of("fieldQueries", List.of(
                Map.of("field", "attributes.amenities.wifi", "query", "wifitokena"),
                Map.of("field", "attributes.amenities.parking.type", "query", "parkingtokenb"))));
        assertThat(mixed.results())
                .noneMatch(hit -> hit.id().equals(fixtureA.getId()) || hit.id().equals(fixtureB.getId()));

        // A's real combination: matches A only.
        SearchResponse real = api.searchByFields(Map.of("fieldQueries", List.of(
                Map.of("field", "attributes.amenities.wifi", "query", "wifitokena"),
                Map.of("field", "attributes.amenities.parking.type", "query", "parkingtokena"))));
        assertThat(real.results()).anyMatch(hit -> hit.id().equals(fixtureA.getId()));
        assertThat(real.results()).noneMatch(hit -> hit.id().equals(fixtureB.getId()));
    }

    @Test
    @DisplayName("matchAll requires both terms within one field, not just somewhere in the document")
    void matchAllRequiresTermsWithinOneField() {
        // No single field in the generated data contains both "cafe" (name/category) and
        // "budapest" (address.city only) - the old _all-based "and" would have matched every
        // Budapest cafe; the per-field disjuncts rewrite (see PlaceSearchService.textQuery)
        // requires both terms in the same field, so nothing matches.
        SearchResponse strict = api.search("q=cafe%20budapest&matchAll=true&limit=20");
        assertThat(strict.results()).isEmpty();

        SearchResponse loose = api.search("q=cafe%20budapest&matchAll=false&limit=20");
        assertThat(loose.results()).isNotEmpty();
    }

    @Test
    @DisplayName("includeAttributes=true lets plain q reach attributes.*")
    void includeAttributesOptsIntoAttributeSearch() {
        Place fixture = saveFixture("Include Attributes Fixture",
                Map.of("amenities", Map.of("wifi", "includeattrstoken")));
        awaitIndexedByField("attributes.amenities.wifi", "includeattrstoken", fixture.getId());

        SearchResponse excluded = api.search("q=includeattrstoken");
        assertThat(excluded.results()).noneMatch(hit -> hit.id().equals(fixture.getId()));

        SearchResponse included = api.search("q=includeattrstoken&includeAttributes=true");
        assertThat(included.results()).anyMatch(hit -> hit.id().equals(fixture.getId()));
    }

    @Test
    @DisplayName("queryType selects the FTS comparison mode")
    void queryTypeSelectsComparisonMode() {
        Place fixture = saveFixture("Query Type Fixture",
                Map.of("amenities", Map.of("wifi", "querytypetoken")));
        awaitIndexedByField("attributes.amenities.wifi", "querytypetoken", fixture.getId());

        assertThat(matchesFixture(fixture, "q=querytypetoken&queryType=match_phrase")).isTrue();
        assertThat(matchesFixture(fixture, "q=querytypetoken&queryType=term")).isTrue();
        // term/prefix/wildcard/regexp compare raw, lower-cased indexed terms - an upper-case
        // query does not match (docs/n1ql-fts-queries.md §4b).
        assertThat(matchesFixture(fixture, "q=QUERYTYPETOKEN&queryType=term")).isFalse();
        assertThat(matchesFixture(fixture, "q=querytype&queryType=prefix")).isTrue();
        assertThat(matchesFixture(fixture, "q=querytype*&queryType=wildcard")).isTrue();
        assertThat(matchesFixture(fixture, "q=querytype.*&queryType=regexp")).isTrue();
    }

    private boolean matchesFixture(Place fixture, String rawQuery) {
        return api.search(rawQuery + "&includeAttributes=true").results().stream()
                .anyMatch(hit -> hit.id().equals(fixture.getId()));
    }

    @Test
    @DisplayName("POST field-scoped queries support a comparison mode per field")
    void fieldScopedSearchSupportsQueryTypePerField() {
        Place fixture = saveFixture("Field QueryType Fixture",
                amenities("fieldqtypewifi", "fieldqtypeparking"));
        awaitIndexedByField("attributes.amenities.wifi", "fieldqtypewifi", fixture.getId());

        SearchResponse response = api.searchByFields(Map.of("fieldQueries", List.of(
                Map.of("field", "attributes.amenities.wifi", "query", "fieldqtypewifi"),
                Map.of("field", "attributes.amenities.parking.type", "query", "fieldqtypepark",
                        "queryType", "prefix"))));

        assertThat(response.results()).anyMatch(hit -> hit.id().equals(fixture.getId()));
    }

    @Test
    @DisplayName("invalid queryType is rejected on both endpoints")
    void invalidQueryTypeIsRejected() {
        assertThat(api.statusOf("q=cafe&queryType=banana")).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(api.statusOfFields(Map.of("fieldQueries", List.of(
                Map.of("field", "description", "query", "cafe", "queryType", "banana")))))
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    @DisplayName("queryType=fuzzy currently returns no rows through a Fetch (known Couchbase 8.0.0 issue, docs §4c)")
    void fuzzyQueryTypeCurrentlyBroken() {
        // IndexFtsSearch finds and scores fuzzy matches correctly (verified manually with a
        // covered id+score-only query) - but the moment the statement also needs a Fetch for
        // any other projected field, which this API's PROJECTION always does, every row is
        // lost. Measured as a server-side defect on Couchbase 8.0.0, not application logic -
        // see docs/n1ql-fts-queries.md §4c. Documented here so a Couchbase upgrade that fixes
        // it makes this test fail loudly instead of the feature silently staying broken.
        SearchResponse response = api.search("q=cafe&queryType=fuzzy&limit=5&explain=true");

        assertThat(response.plan()).anyMatch(step -> step.contains("IndexFtsSearch(places_text_idx)"));
        assertThat(response.results()).isEmpty();
    }

    private Map<String, Object> amenities(String wifi, String parkingType) {
        Map<String, Object> parking = new LinkedHashMap<>();
        parking.put("type", parkingType);
        Map<String, Object> amenities = new LinkedHashMap<>();
        amenities.put("wifi", wifi);
        amenities.put("parking", parking);
        return Map.of("amenities", amenities);
    }

    /** Saves a minimal, otherwise-ordinary Place with the given attributes, tracked for
     * automatic cleanup in {@link #cleanUpFixtures}. */
    private Place saveFixture(String name, Map<String, Object> attributes) {
        Place place = new Place();
        place.setId("fixture-" + UUID.randomUUID());
        place.setName(name);
        place.setCategory("Cafe");
        place.setDescription("fixture document for attributes tests");
        place.setTags(List.of("fixture"));
        place.setAddress(new Address("1 Test St", "Testville", "Test Region", "00000", "Testland"));
        place.setLocation(new GeoPoint(19.0402, 47.4979));
        place.setPhone("+1-000-0000000");
        place.setWebsite("https://example.com");
        place.setRating(4.0);
        place.setReviewCount(0);
        place.setReviews(List.of());
        place.setAttributes(attributes);
        place.setCreatedAt(Instant.now());
        repository.save(place);
        fixtureIds.add(place.getId());
        return place;
    }

    /**
     * Polls the field-scoped POST search until a freshly saved fixture is indexed. A brand
     * new value on an already-mapped field path (measured against the dev stack: ~15-18s,
     * not the sub-second latency a value update on a long-indexed field usually gets) is
     * slower than the bulk-seeded {@link #awaitFullyIndexed}, so this gets its own, more
     * patient budget.
     */
    private void awaitIndexedByField(String field, String value, String expectedId) {
        Awaitility.await("fixture document indexed at " + field)
                .atMost(Duration.ofSeconds(90))
                .pollInterval(Duration.ofSeconds(2))
                .until(() -> isIndexedByField(field, value, expectedId));
    }

    private boolean isIndexedByField(String field, String value, String expectedId) {
        return api.searchByFields(Map.of("fieldQueries", List.of(Map.of("field", field, "query", value))))
                .results().stream().anyMatch(hit -> hit.id().equals(expectedId));
    }
}
