package zoli.couchbaseftsdemo.place;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Stored as {"lon": ..., "lat": ...}, one of the geopoint formats natively
 * understood by Couchbase FTS geo queries.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class GeoPoint {

    private double lon;
    private double lat;
}
