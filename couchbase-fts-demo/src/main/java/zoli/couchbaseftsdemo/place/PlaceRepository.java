package zoli.couchbaseftsdemo.place;

import org.springframework.data.couchbase.repository.CouchbaseRepository;

public interface PlaceRepository extends CouchbaseRepository<Place, String> {
}
