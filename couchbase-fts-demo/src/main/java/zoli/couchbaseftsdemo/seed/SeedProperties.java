package zoli.couchbaseftsdemo.seed;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.seed")
public record SeedProperties(boolean enabled, long targetCount, int batchSize) {

    public SeedProperties {
        if (targetCount <= 0) {
            targetCount = 20_000;
        }
        if (batchSize <= 0) {
            batchSize = 500;
        }
    }
}
