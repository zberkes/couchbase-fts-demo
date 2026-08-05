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
import com.couchbase.client.java.manager.collection.CollectionManager;
import com.couchbase.client.java.manager.collection.ScopeSpec;
import com.couchbase.client.java.manager.search.SearchIndex;

import zoli.couchbaseftsdemo.search.SearchProperties;

/**
 * Creates whatever the search API needs but is missing: the scope, the collection, the
 * GSI indexes, the FTS indexes. Anything that already exists is left alone. The Docker
 * init script only has to produce an empty bucket, so pointing the app at one - including
 * the bare bucket a Testcontainers instance hands out - is enough to reach a working state.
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
            log.info("Provisioning disabled (app.provision.enabled=false).");
            return;
        }
        ensureScopeAndCollection();
        ensureGsiIndexes();
        ensureFtsIndexes();
    }

    private void ensureScopeAndCollection() {
        CollectionManager collections = cluster.bucket(properties.bucket()).collections();
        List<ScopeSpec> scopes = collections.getAllScopes();

        if (scopes.stream().noneMatch(scope -> scope.name().equals(properties.scope()))) {
            collections.createScope(properties.scope());
            log.info("Scope '{}' created.", properties.scope());
            scopes = collections.getAllScopes();
        }

        boolean collectionExists = scopes.stream()
                .filter(scope -> scope.name().equals(properties.scope()))
                .flatMap(scope -> scope.collections().stream())
                .anyMatch(collection -> collection.name().equals(properties.collection()));
        if (!collectionExists) {
            collections.createCollection(properties.scope(), properties.collection());
            log.info("Collection '{}.{}' created.", properties.scope(), properties.collection());
        }
    }

    private void ensureGsiIndexes() {
        String keyspace = properties.keyspace();
        runStatement("CREATE PRIMARY INDEX IF NOT EXISTS ON " + keyspace, "#primary");
        runStatement("CREATE INDEX IF NOT EXISTS " + CATEGORY_RATING_INDEX + " ON " + keyspace
                + "(category, rating)", CATEGORY_RATING_INDEX);
        runStatement("CREATE INDEX IF NOT EXISTS " + RATING_INDEX + " ON " + keyspace + "(rating)",
                RATING_INDEX);
    }

    /**
     * Retries because the query service, and a freshly created collection, both take a
     * moment to become visible - on a cold cluster the first statement typically fails a
     * few times before the keyspace resolves.
     */
    private void runStatement(String statement, String label) {
        RuntimeException last = null;
        for (int attempt = 1; attempt <= 30; attempt++) {
            try {
                cluster.query(statement);
                log.info("GSI index '{}' is present.", label);
                return;
            } catch (RuntimeException ex) {
                last = ex;
                log.debug("GSI index '{}' not ready (attempt {}/30): {}", label, attempt, ex.toString());
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw ex;
                }
            }
        }
        log.error("Could not create GSI index '{}' after 30 attempts.", label);
        throw last;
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
            JsonObject planParams = json.getObject("planParams");
            log.info("FTS index '{}' created ({} partition(s), {} replica(s)) - it will index "
                    + "existing documents in the background.",
                    name, planParams.get("indexPartitions"), planParams.get("numReplicas"));
        }
    }

    /**
     * Spreads the index across the search nodes, when configured to. The JSON files carry
     * the single-node defaults (one partition, no replica); a cluster that runs the search
     * service on several nodes needs at least one partition per such node, or the whole
     * index is built and served by exactly one of them.
     * <p>
     * Only applied at creation time. Repartitioning an index that already exists means
     * rebuilding it from scratch, which is not something a startup hook should decide to
     * do - change it in the console, or drop the index and restart.
     */
    private void applyPlanParams(JsonObject json) {
        ProvisionProperties.Fts fts = provisionProperties.fts();
        if (!fts.overridesAnything()) {
            return;
        }
        JsonObject planParams = json.getObject("planParams");
        if (planParams == null) {
            planParams = JsonObject.create();
            json.put("planParams", planParams);
        }
        if (fts.indexPartitions() != null) {
            planParams.put("indexPartitions", fts.indexPartitions());
        }
        if (fts.numReplicas() != null) {
            planParams.put("numReplicas", fts.numReplicas());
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
        applyPlanParams(json);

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
