package zoli.couchbaseftsdemo.provision;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.stereotype.Component;

import com.couchbase.client.java.Cluster;
import com.couchbase.client.java.json.JsonObject;
import com.couchbase.client.java.manager.search.SearchIndex;

import zoli.couchbaseftsdemo.search.SearchProperties;

/**
 * Creates the GSI and FTS indexes the search API needs, at startup, if they are not
 * there yet. The Docker init script only has to get as far as a bucket with the scope
 * and collection in it; everything below that is the application's business, so a fresh
 * cluster reaches a working state by starting the app.
 * <p>
 * Runs before {@code PlaceDataSeeder} because the seeder counts existing documents,
 * which needs an index to answer.
 */
@Component
@Order(CouchbaseProvisioner.ORDER)
public class CouchbaseProvisioner implements ApplicationRunner {

    public static final int ORDER = 0;

    /** Serves category equality, and category+rating together. */
    public static final String CATEGORY_RATING_INDEX = "idx_places_category_rating";
    /** rating is the second column of the composite index, so a rating-only filter needs its own. */
    public static final String RATING_INDEX = "idx_places_rating";

    private static final String FTS_DEFINITIONS = "classpath:couchbase/fts/*.json";

    private static final Logger log = LoggerFactory.getLogger(CouchbaseProvisioner.class);

    private final Cluster cluster;
    private final SearchProperties properties;
    private final ProvisionProperties provisionProperties;
    private final ResourcePatternResolver resourceResolver = new PathMatchingResourcePatternResolver();

    public CouchbaseProvisioner(Cluster cluster, SearchProperties properties,
            ProvisionProperties provisionProperties) {
        this.cluster = cluster;
        this.properties = properties;
        this.provisionProperties = provisionProperties;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!provisionProperties.enabled()) {
            log.info("Index provisioning disabled (app.provision.enabled=false).");
            return;
        }
        ensureGsiIndexes();
        ensureFtsIndexes();
    }

    private void ensureGsiIndexes() {
        String keyspace = properties.keyspace();
        runStatement("CREATE PRIMARY INDEX IF NOT EXISTS ON " + keyspace, "#primary");
        runStatement("CREATE INDEX IF NOT EXISTS " + CATEGORY_RATING_INDEX + " ON " + keyspace
                + "(category, rating)", CATEGORY_RATING_INDEX);
        runStatement("CREATE INDEX IF NOT EXISTS " + RATING_INDEX + " ON " + keyspace + "(rating)",
                RATING_INDEX);
    }

    private void runStatement(String statement, String label) {
        try {
            cluster.query(statement);
            log.info("GSI index '{}' is present.", label);
        } catch (RuntimeException ex) {
            log.error("Could not create GSI index '{}': {}", label, ex.toString());
            throw ex;
        }
    }

    private void ensureFtsIndexes() {
        List<Resource> definitions;
        try {
            definitions = List.of(resourceResolver.getResources(FTS_DEFINITIONS));
        } catch (IOException ex) {
            throw new IllegalStateException("Could not read FTS index definitions from " + FTS_DEFINITIONS, ex);
        }
        if (definitions.isEmpty()) {
            log.warn("No FTS index definitions found at {}", FTS_DEFINITIONS);
            return;
        }

        Set<String> existing = cluster.searchIndexes().getAllIndexes().stream()
                .map(SearchIndex::name)
                .collect(Collectors.toSet());

        for (Resource definition : definitions) {
            JsonObject json = readAndRetarget(definition);
            String name = json.getString("name");
            if (existing.contains(name)) {
                log.info("FTS index '{}' already exists.", name);
                continue;
            }
            cluster.searchIndexes().upsertIndex(SearchIndex.fromJson(json.toString()));
            log.info("FTS index '{}' created - it will index existing documents in the background.", name);
        }
    }

    /**
     * Points a definition at the configured keyspace. The JSON files are authored against
     * one bucket/scope/collection; rewriting {@code sourceName} and the single
     * {@code types} key keeps them correct when those names are configured differently.
     */
    private JsonObject readAndRetarget(Resource definition) {
        String raw;
        try {
            raw = definition.getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("Could not read " + definition.getDescription(), ex);
        }

        JsonObject json = JsonObject.fromJson(raw);
        json.put("sourceName", properties.bucket());

        JsonObject types = json.getObject("params").getObject("mapping").getObject("types");
        List<String> keys = List.copyOf(types.getNames());
        if (keys.size() != 1) {
            throw new IllegalStateException(definition.getDescription()
                    + " must map exactly one scope.collection, found " + keys);
        }
        String target = properties.scope() + "." + properties.collection();
        if (!keys.getFirst().equals(target)) {
            Object mapping = types.get(keys.getFirst());
            types.removeKey(keys.getFirst());
            types.put(target, mapping);
        }
        return json;
    }
}
