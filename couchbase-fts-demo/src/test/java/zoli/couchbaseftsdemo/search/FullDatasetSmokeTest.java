package zoli.couchbaseftsdemo.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.abort;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.couchbase.client.java.Cluster;

import zoli.couchbaseftsdemo.provision.CouchbaseProvisioner;
import zoli.couchbaseftsdemo.seed.SeedProperties;

/**
 * Runs against a real, already-populated cluster - by default the local
 * {@code docker compose up -d} one, but any cluster reachable from here will do; see
 * {@link ClusterUnderTest}. It asserts the things only the full dataset can show: that the
 * seeded volume is there and fully indexed, that geo radii isolate cities cleanly, and that
 * scores survive on a result set big enough for the planner to get clever.
 * <p>
 * Nothing here is pinned to a hostname, a keyspace or an index name: the keyspace and index
 * names come from {@code app.search.*} and the expected document count from
 * {@code app.seed.target-count}, so pointing the suite at another cluster needs no edit.
 * <p>
 * Excluded from {@code ./gradlew test}; run it with {@code ./gradlew smokeTest}. It aborts
 * rather than fails when the cluster is unreachable, so it never turns a missing
 * environment into a red build.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // Touch nothing: the data and indexes are the fixture, not something to create.
        "app.provision.enabled=false",
        "app.seed.enabled=false"
})
@Tag("smoke")
class FullDatasetSmokeTest {

    /**
     * The same value the application will connect with, resolved before the Spring context
     * exists so the precondition below can run without it.
     */
    @DynamicPropertySource
    static void couchbaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.couchbase.connection-string", ClusterUnderTest::connectionString);
        ClusterUnderTest.username().ifPresent(u -> registry.add("spring.couchbase.username", () -> u));
        ClusterUnderTest.password().ifPresent(p -> registry.add("spring.couchbase.password", () -> p));
    }

    @LocalServerPort
    private int port;

    @Autowired
    private Cluster cluster;

    @Autowired
    private SearchProperties searchProperties;

    @Autowired
    private SeedProperties seedProperties;

    private SearchApiClient api;

    private long expectedDocuments() {
        return seedProperties.targetCount();
    }

    /** The plan entries PlaceSearchService reports for an FTS scan and for a WITH binding. */
    private static String ftsScan(String index) {
        return "IndexFtsSearch(" + index + ")";
    }

    private static String subquery(String index) {
        return "SubquerySearch(" + index + ")";
    }

    @BeforeEach
    void setUpClient() {
        api = new SearchApiClient(port);
    }

    /**
     * A plain TCP connect, not an HTTP probe: it is the one check that works the same for a
     * local {@code couchbase://} cluster and a TLS-only managed one, where the management
     * port differs and the certificate would need trusting first.
     */
    @BeforeAll
    static void requireReachableCluster() {
        ClusterUnderTest.Endpoint endpoint = ClusterUnderTest.firstSeed();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(endpoint.host(), endpoint.port()), 2000);
        } catch (IOException ex) {
            abort("No Couchbase at %s:%d (from %s) - run 'docker compose up -d', or point the suite "
                    .formatted(endpoint.host(), endpoint.port(), ClusterUnderTest.connectionString())
                    + "elsewhere with -Pcouchbase.connectionString=... (" + ex + ")");
        }
    }

    @Test
    @DisplayName("the full dataset is present and every FTS index has caught up")
    void datasetIsFullyIndexed() {
        long documents = cluster.query("SELECT RAW COUNT(*) FROM " + searchProperties.keyspace())
                .rowsAs(Long.class).getFirst();
        assertThat(documents).isEqualTo(expectedDocuments());

        assertThat(cluster.searchIndexes().getIndexedDocumentsCount(searchProperties.textIndex()))
                .as("text index still ingesting - wait for it before trusting the rest")
                .isEqualTo(expectedDocuments());
        assertThat(cluster.searchIndexes().getIndexedDocumentsCount(searchProperties.geoIndex()))
                .isEqualTo(expectedDocuments());
        assertThat(cluster.searchIndexes().getIndexedDocumentsCount(searchProperties.combinedIndex()))
                .isEqualTo(expectedDocuments());
    }

    @Test
    @DisplayName("a 20km radius around each anchor city returns that city only")
    void geoRadiiIsolateCities() {
        Map<String, double[]> anchors = Map.of(
                "Budapest", new double[] { 47.4979, 19.0402 },
                "Tokyo", new double[] { 35.6762, 139.6503 },
                "Sydney", new double[] { -33.8688, 151.2093 },
                "New York", new double[] { 40.7128, -74.0060 });

        anchors.forEach((city, point) -> {
            SearchResponse response = api.search(
                    "lat=%s&lon=%s&distance=20km&limit=100".formatted(point[0], point[1]));
            assertThat(response.results()).as("%s should have matches", city).isNotEmpty();
            assertThat(response.results())
                    .as("20km around %s leaked other cities", city)
                    .allSatisfy(hit -> assertThat(hit.address().getCity()).isEqualTo(city));
        });
    }

    @Test
    @DisplayName("a single-index text search scores every row, however it is filtered")
    void scoresSurviveOnTheFullSet() {
        // These lost SEARCH_SCORE() on most rows before the USE INDEX hint kept the GSI
        // out of the intersect - 48 of 50 in one measurement.
        for (String query : List.of(
                "q=cafe&limit=50",
                "q=cafe&category=Cafe&limit=50",
                "q=cafe&category=Cafe&minRating=4&limit=50",
                "q=cafe&minRating=4&maxRating=5&limit=50")) {
            SearchResponse response = api.search(query);
            assertThat(response.results()).as("%s returned nothing", query).isNotEmpty();
            assertThat(response.results())
                    .as("%s lost the relevance score on some rows", query)
                    .allSatisfy(hit -> assertThat(hit.score()).isNotNull());
        }
    }

    @Test
    @DisplayName("text plus geo stays a single scan and scores on the first execution")
    void textAndGeoUseTheCombinedIndex() {
        // This used to be two intersecting FTS scans, which cost ~500ms on the full set
        // and could return rows with no score at all on the first execution of a query
        // shape. One conjuncts query over the combined index removes both problems -
        // regressing to the intersect would show up as an IntersectScan here.
        String query = "q=cafe&lat=51.5074&lon=-0.1278&distance=25km&category=Cafe&limit=50";

        SearchResponse response = api.search(query + "&explain=true");
        assertThat(response.plan())
                .anyMatch(step -> step.contains(ftsScan(searchProperties.combinedIndex())))
                .noneMatch(step -> step.contains("IntersectScan"));
        assertThat(response.results()).isNotEmpty();
        assertThat(response.results()).allSatisfy(hit -> assertThat(hit.score()).isNotNull());
    }

    @Test
    @DisplayName("text plus geo without a score sort intersects two id lists instead")
    void textAndGeoWithoutScoreIntersectIds() {
        // No limit in the base query: the id-set comparison below only holds while the
        // whole result set fits inside one page, so the limit is set once, per call.
        String query = "q=cafe&lat=51.5074&lon=-0.1278&distance=25km&category=Cafe";

        SearchResponse response = api.search(query + "&sort=rating&limit=50&explain=true");
        assertThat(response.plan())
                .anyMatch(step -> step.contains(subquery(searchProperties.textIndex())))
                .anyMatch(step -> step.contains(subquery(searchProperties.geoIndex())))
                .anyMatch(step -> step.contains("KeyScan"))
                .noneMatch(step -> step.contains("IntersectScan"));
        assertThat(response.results()).isNotEmpty();
        assertThat(response.results()).allSatisfy(hit -> assertThat(hit.score()).isNull());

        // The two paths must agree on which documents match; they differ only in ordering.
        SearchResponse byRating = api.search(query + "&sort=rating&limit=100");
        SearchResponse byScore = api.search(query + "&limit=100");
        assertThat(byRating.count()).as("result set outgrew the page - comparison invalid")
                .isLessThan(100);
        assertThat(ids(byRating)).isEqualTo(ids(byScore));
    }

    private static Set<String> ids(SearchResponse response) {
        return response.results().stream().map(PlaceHit::id).collect(Collectors.toSet());
    }

    @Test
    @DisplayName("every filter combination goes through the index it claims")
    void plansMatchWhatTheApiReports() {
        Map<String, String> expectations = Map.of(
                "q=cafe", ftsScan(searchProperties.textIndex()),
                "lat=51.5074&lon=-0.1278&distance=5km", ftsScan(searchProperties.geoIndex()),
                "q=cafe&lat=51.5074&lon=-0.1278&distance=5km", ftsScan(searchProperties.combinedIndex()),
                "q=cafe&lat=51.5074&lon=-0.1278&distance=5km&sort=rating", "KeyScan",
                "category=Museum", CouchbaseProvisioner.CATEGORY_RATING_INDEX,
                "category=Museum&minRating=4", CouchbaseProvisioner.CATEGORY_RATING_INDEX,
                "minRating=4.5", CouchbaseProvisioner.RATING_INDEX,
                "maxRating=2", CouchbaseProvisioner.RATING_INDEX);

        expectations.forEach((query, expectedOperator) -> {
            SearchResponse response = api.search(query + "&limit=10&explain=true");
            assertThat(response.plan())
                    .as("%s did not go through %s", query, expectedOperator)
                    .anyMatch(step -> step.contains(expectedOperator));
            assertThat(response.expectedIndexes())
                    .as("expectedIndexes disagrees with the actual plan for %s", query)
                    .allSatisfy(index -> assertThat(String.join(",", response.plan())).contains(index));
        });
    }

    @Test
    @DisplayName("filters actually constrain the results")
    void filtersAreApplied() {
        assertThat(api.search("minRating=4.5&limit=100").results())
                .allSatisfy(hit -> assertThat(hit.rating()).isGreaterThanOrEqualTo(4.5));
        assertThat(api.search("maxRating=2&limit=100").results())
                .allSatisfy(hit -> assertThat(hit.rating()).isLessThanOrEqualTo(2.0));
        assertThat(api.search("minRating=3&maxRating=3.5&limit=100").results())
                .allSatisfy(hit -> assertThat(hit.rating()).isBetween(3.0, 3.5));
        assertThat(api.search("category=Spa&minRating=4&limit=100").results())
                .allSatisfy(hit -> {
                    assertThat(hit.category()).isEqualTo("Spa");
                    assertThat(hit.rating()).isGreaterThanOrEqualTo(4.0);
                });
    }

    @Test
    @DisplayName("paging over the full set never repeats a document")
    void pagingIsStable() {
        List<String> ids = List.of(0, 50, 100).stream()
                .flatMap(offset -> api.search("category=Cafe&sort=name&limit=50&offset=" + offset)
                        .results().stream().map(PlaceHit::id))
                .toList();

        assertThat(ids).hasSize(150);
        assertThat(ids.stream().collect(Collectors.toSet())).hasSize(150);
    }

}
