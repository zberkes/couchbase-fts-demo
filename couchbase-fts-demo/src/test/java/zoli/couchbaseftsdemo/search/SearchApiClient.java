package zoli.couchbaseftsdemo.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

/**
 * Thin wrapper over the search endpoints for tests. URIs are built absolute and
 * pre-encoded so that a search term containing {@code {} } is sent as text instead of
 * being taken for a URI template variable - which is the whole point of the hostile-input
 * assertions.
 */
class SearchApiClient {

    private final RestClient client;
    private final String baseUrl;

    SearchApiClient(int port) {
        this.baseUrl = "http://localhost:" + port;
        this.client = RestClient.builder()
                // Never throw on 4xx/5xx; the tests assert on the status themselves.
                .defaultStatusHandler(status -> true, (request, response) -> {
                })
                .build();
    }

    SearchResponse search(String rawQuery) {
        ResponseEntity<SearchResponse> response = client.get()
                .uri(URI.create(baseUrl + "/api/places/search?" + rawQuery))
                .retrieve()
                .toEntity(SearchResponse.class);
        assertThat(response.getStatusCode()).as("GET /api/places/search?%s", rawQuery)
                .isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    SearchResponse searchFor(String term) {
        return search("q=" + URLEncoder.encode(term, StandardCharsets.UTF_8));
    }

    SearchResponse searchByFields(Object requestBody) {
        ResponseEntity<SearchResponse> response = client.post()
                .uri(URI.create(baseUrl + "/api/places/search"))
                .contentType(MediaType.APPLICATION_JSON)
                .body(requestBody)
                .retrieve()
                .toEntity(SearchResponse.class);
        assertThat(response.getStatusCode()).as("POST /api/places/search %s", requestBody)
                .isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    HttpStatusCode statusOfFields(Object requestBody) {
        return client.post()
                .uri(URI.create(baseUrl + "/api/places/search"))
                .contentType(MediaType.APPLICATION_JSON)
                .body(requestBody)
                .retrieve()
                .toBodilessEntity()
                .getStatusCode();
    }

    HttpStatusCode statusOf(String rawQuery) {
        return client.get()
                .uri(URI.create(baseUrl + "/api/places/search?" + rawQuery))
                .retrieve()
                .toBodilessEntity()
                .getStatusCode();
    }

    ResponseEntity<Map> byId(String id) {
        return client.get()
                .uri(URI.create(baseUrl + "/api/places/" + URLEncoder.encode(id, StandardCharsets.UTF_8)))
                .retrieve()
                .toEntity(Map.class);
    }
}
