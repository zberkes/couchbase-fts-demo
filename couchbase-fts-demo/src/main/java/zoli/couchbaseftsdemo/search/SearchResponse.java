package zoli.couchbaseftsdemo.search;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record SearchResponse(
        int count,
        int limit,
        int offset,
        long tookMillis,
        List<String> expectedIndexes,
        List<String> plan,
        List<PlaceHit> results) {
}
