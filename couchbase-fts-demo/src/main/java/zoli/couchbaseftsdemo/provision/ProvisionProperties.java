package zoli.couchbaseftsdemo.provision;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.provision")
public record ProvisionProperties(boolean enabled, Fts fts) {

    public ProvisionProperties {
        if (fts == null) {
            fts = new Fts(null, null);
        }
    }

    /**
     * Overrides for the {@code planParams} of every FTS index this app creates. Both are
     * nullable on purpose: unset means "keep whatever the JSON definition says", which is
     * the single-node dev default of one partition and no replica.
     * <p>
     * On a cluster where only some nodes run the search service, one partition puts the
     * whole index on one of them - the others idle while that one carries the index in
     * memory, and losing it loses the index until it is rebuilt. Partitions are what spread
     * an index across search nodes, so set this to at least their number.
     */
    public record Fts(Integer indexPartitions, Integer numReplicas) {

        public Fts {
            if (indexPartitions != null && indexPartitions < 1) {
                throw new IllegalArgumentException(
                        "app.provision.fts.index-partitions must be at least 1, was " + indexPartitions);
            }
            if (numReplicas != null && numReplicas < 0) {
                throw new IllegalArgumentException(
                        "app.provision.fts.num-replicas cannot be negative, was " + numReplicas);
            }
        }

        public boolean overridesAnything() {
            return indexPartitions != null || numReplicas != null;
        }
    }
}
