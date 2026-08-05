package zoli.couchbaseftsdemo.search;

import java.util.Optional;

/**
 * Where the smoke test should look for a cluster. Resolved from a system property, then an
 * environment variable, then the local docker-compose default - the same precedence the
 * application itself uses, so the suite and the app agree without either being edited.
 *
 * <pre>
 * ./gradlew smokeTest                                          # couchbase://localhost
 * ./gradlew smokeTest -Pcouchbase.connectionString=couchbase://n1,n2,n3
 * COUCHBASE_CONNECTION_STRING=couchbases://cb.example.com ./gradlew smokeTest
 * </pre>
 *
 * Credentials work the same way ({@code -Pcouchbase.username} /
 * {@code COUCHBASE_ADMINISTRATOR_USERNAME}); left unset, application.yaml's defaults apply.
 */
final class ClusterUnderTest {

    private static final String DEFAULT_CONNECTION_STRING = "couchbase://localhost";

    /** Non-TLS KV, and the TLS one for couchbases://. Both are always on a data node. */
    private static final int KV_PORT = 11210;
    private static final int KV_TLS_PORT = 11207;

    private ClusterUnderTest() {
    }

    static String connectionString() {
        return resolve("couchbase.connectionString", "COUCHBASE_CONNECTION_STRING")
                .orElse(DEFAULT_CONNECTION_STRING);
    }

    static Optional<String> username() {
        return resolve("couchbase.username", "COUCHBASE_ADMINISTRATOR_USERNAME");
    }

    static Optional<String> password() {
        return resolve("couchbase.password", "COUCHBASE_ADMINISTRATOR_PASSWORD");
    }

    private static Optional<String> resolve(String systemProperty, String environmentVariable) {
        return Optional.ofNullable(System.getProperty(systemProperty))
                .or(() -> Optional.ofNullable(System.getenv(environmentVariable)))
                .map(String::trim)
                .filter(value -> !value.isEmpty());
    }

    /**
     * The first seed node, for a reachability check before the Spring context is built.
     * A connection string is {@code scheme://host[:port][,host[:port]]…[?params]}; only the
     * first host is needed, since a cluster that has one reachable node can be talked to.
     */
    static Endpoint firstSeed() {
        String value = connectionString();
        boolean tls = value.startsWith("couchbases://");

        String withoutScheme = value.substring(value.indexOf("://") + 3);
        String hosts = withoutScheme.split("\\?", 2)[0];
        String first = hosts.split(",", 2)[0].trim();

        int defaultPort = tls ? KV_TLS_PORT : KV_PORT;
        // IPv6 literals are bracketed, so only a colon after the closing bracket is a port.
        int portSeparator = first.lastIndexOf(':');
        if (portSeparator > first.lastIndexOf(']')) {
            return new Endpoint(first.substring(0, portSeparator),
                    Integer.parseInt(first.substring(portSeparator + 1)));
        }
        return new Endpoint(first, defaultPort);
    }

    record Endpoint(String host, int port) {
    }
}
