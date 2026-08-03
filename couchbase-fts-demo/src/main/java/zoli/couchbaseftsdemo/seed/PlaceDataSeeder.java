package zoli.couchbaseftsdemo.seed;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import zoli.couchbaseftsdemo.provision.CouchbaseProvisioner;
import zoli.couchbaseftsdemo.place.Place;
import zoli.couchbaseftsdemo.place.PlaceGenerator;
import zoli.couchbaseftsdemo.place.PlaceRepository;

/**
 * Fills the `documents` collection with generated {@link Place} data on startup,
 * up to {@code app.seed.target-count} documents. Safe to run repeatedly: it only
 * creates as many documents as are missing.
 */
@Component
@Order(CouchbaseProvisioner.ORDER + 1)
public class PlaceDataSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(PlaceDataSeeder.class);

    private final PlaceRepository repository;
    private final SeedProperties seedProperties;
    private final PlaceGenerator generator = new PlaceGenerator();

    public PlaceDataSeeder(PlaceRepository repository, SeedProperties seedProperties) {
        this.repository = repository;
        this.seedProperties = seedProperties;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!seedProperties.enabled()) {
            log.info("Place seeding disabled (app.seed.enabled=false).");
            return;
        }

        long existing = repository.count();
        long target = seedProperties.targetCount();
        if (existing >= target) {
            log.info("Place seeding skipped: {} documents already present (target {}).", existing, target);
            return;
        }

        long toCreate = target - existing;
        log.info("Seeding {} Place documents (existing: {}, target: {})...", toCreate, existing, target);

        long created = 0;
        while (created < toCreate) {
            int batchSize = (int) Math.min(seedProperties.batchSize(), toCreate - created);
            List<Place> batch = generator.generate(batchSize);
            batch.parallelStream().forEach(repository::save);
            created += batchSize;
            log.info("Seeded {}/{} documents", created, toCreate);
        }

        log.info("Place seeding complete: {} documents created.", created);
    }
}
