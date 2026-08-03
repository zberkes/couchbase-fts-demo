package zoli.couchbaseftsdemo.provision;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.provision")
public record ProvisionProperties(boolean enabled) {
}
