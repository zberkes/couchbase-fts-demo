package zoli.couchbaseftsdemo.search;

import java.util.regex.Pattern;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.search")
public record SearchProperties(
        String bucket,
        String scope,
        String collection,
        String textIndex,
        String geoIndex,
        String combinedIndex,
        int defaultLimit,
        int maxLimit) {

    /**
     * Keyspace and index names are interpolated into the N1QL statement (they cannot
     * be bound as parameters), so they are restricted to plain identifiers. Everything
     * a caller supplies is passed as a named parameter instead.
     */
    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("[A-Za-z0-9_.\\-%]+");

    public SearchProperties {
        requireSafe(bucket, "bucket");
        requireSafe(scope, "scope");
        requireSafe(collection, "collection");
        requireSafe(textIndex, "textIndex");
        requireSafe(geoIndex, "geoIndex");
        requireSafe(combinedIndex, "combinedIndex");
        if (defaultLimit <= 0) {
            defaultLimit = 20;
        }
        if (maxLimit <= 0) {
            maxLimit = 100;
        }
    }

    private static void requireSafe(String value, String name) {
        if (value == null || !SAFE_IDENTIFIER.matcher(value).matches()) {
            throw new IllegalArgumentException(
                    "app.search." + name + " must match " + SAFE_IDENTIFIER.pattern() + " but was: " + value);
        }
    }

    public String keyspace() {
        return "`" + bucket + "`.`" + scope + "`.`" + collection + "`";
    }
}
