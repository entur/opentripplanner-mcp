package org.entur.mcp.services;

import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import org.entur.mcp.TestFixtures;
import org.entur.mcp.exception.GeocodingException;
import org.entur.mcp.exception.ValidationException;
import org.entur.mcp.model.Location;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

@DisplayName("GeocoderService Unit Tests")
class GeocoderServiceTest {

    private MockWebServer mockWebServer;
    private GeocoderService geocoderService;

    @BeforeEach
    void setUp() throws IOException {
        mockWebServer = new MockWebServer();
        mockWebServer.start();

        String baseUrl = mockWebServer.url("/geocoder").toString();
        geocoderService = new GeocoderService(baseUrl, "test-client");
    }

    @AfterEach
    void tearDown() {
        mockWebServer.close();
    }

    // ==================== handleGeocodeRequest Tests ====================

    @Test
    @DisplayName("Should successfully geocode valid location")
    void handleGeocodeRequest_withValidResponse_shouldParseCorrectly() {
        // Arrange
        String mockResponse = TestFixtures.createGeocoderResponse("Oslo S", 59.911, 10.748);
        mockWebServer.enqueue(new MockResponse.Builder()
            .body(mockResponse)
            .addHeader("Content-Type", "application/json").build());

        // Act
        Map<String, Object> result = geocoderService.handleGeocodeRequest("Oslo S", 5);

        // Assert
        assertThat(result).isNotNull();
        assertThat(result).containsKey("features");

        List<Object> features = (List<Object>) result.get("features");
        assertThat(features).hasSize(1);
    }

    @Test
    @DisplayName("Should send the search text and limit as v3 parameters")
    void handleGeocodeRequest_shouldSendTextAsQ() throws InterruptedException {
        mockWebServer.enqueue(new MockResponse.Builder()
            .body(TestFixtures.createEmptyGeocoderResponse()).build());

        geocoderService.handleGeocodeRequest("Oslo S", 5);

        var url = mockWebServer.takeRequest().getUrl();
        assertThat(url.queryParameter("q")).isEqualTo("Oslo S");
        assertThat(url.queryParameter("limit")).isEqualTo("5");
    }

    @Test
    @DisplayName("Should throw ValidationException when text is null")
    void handleGeocodeRequest_withNullText_shouldThrowValidationException() {
        assertThatThrownBy(() -> geocoderService.handleGeocodeRequest(null, 5))
            .isInstanceOf(ValidationException.class)
            .hasMessageContaining("text cannot be null or empty");
    }

    @Test
    @DisplayName("Should throw ValidationException when text is empty")
    void handleGeocodeRequest_withEmptyText_shouldThrowValidationException() {
        assertThatThrownBy(() -> geocoderService.handleGeocodeRequest("", 5))
            .isInstanceOf(ValidationException.class)
            .hasMessageContaining("text cannot be null or empty");
    }

    @Test
    @DisplayName("Should throw GeocodingException on 500 response")
    void handleGeocodeRequest_with500Response_shouldThrowGeocodingException() {
        // Arrange
        mockWebServer.enqueue(new MockResponse.Builder()
            .code(500)
            .body("Internal Server Error").build());

        // Act & Assert
        assertThatThrownBy(() -> geocoderService.handleGeocodeRequest("Oslo S", 5))
            .isInstanceOf(GeocodingException.class)
            .hasMessageContaining("status 500");
    }

    @Test
    @DisplayName("Should throw GeocodingException on invalid JSON response")
    void handleGeocodeRequest_withInvalidJSON_shouldThrowGeocodingException() {
        // Arrange
        mockWebServer.enqueue(new MockResponse.Builder()
            .code(200)
            .body("This is not JSON").build());

        // Act & Assert
        assertThatThrownBy(() -> geocoderService.handleGeocodeRequest("Oslo S", 5))
            .isInstanceOf(GeocodingException.class)
            .hasMessageContaining("Invalid response format");
    }

    @Test
    @DisplayName("Should limit results to maxResults")
    void handleGeocodeRequest_shouldLimitResultsToMaxResults() {
        // Arrange
        String mockResponse = TestFixtures.createGeocoderResponseMultiple(10);
        mockWebServer.enqueue(new MockResponse.Builder()
            .code(200)
            .body(mockResponse).build());

        // Act
        Map<String, Object> result = geocoderService.handleGeocodeRequest("test", 3);

        // Assert
        List<Object> features = (List<Object>) result.get("features");
        assertThat(features).hasSize(3);
    }

    @Test
    @DisplayName("Should throw ValidationException when maxResults is zero")
    void handleGeocodeRequest_withZeroMaxResults_shouldThrowValidationException() {
        // Act & Assert
        assertThatThrownBy(() -> geocoderService.handleGeocodeRequest("Oslo", 0))
            .isInstanceOf(ValidationException.class)
            .hasMessageContaining("maxResults must be at least 1");
    }

    // ==================== geocodeIfNeeded Tests ====================

    @Test
    @DisplayName("Should parse coordinate string directly")
    void geocodeIfNeeded_withCoordinateString_shouldReturnLocation() {
        // Act
        Location location = geocoderService.geocodeIfNeeded("59.911,10.748");

        // Assert
        assertThat(location).isNotNull();
        assertThat(location.getLatitude()).isEqualTo(59.911, within(0.001));
        assertThat(location.getLongitude()).isEqualTo(10.748, within(0.001));
        assertThat(location.getPlace()).isEqualTo("coordinate");
    }

    @Test
    @DisplayName("Should reject coordinates that are not a place on Earth, without calling upstream")
    void geocodeIfNeeded_withImpossibleCoordinates_shouldThrowValidationException() {
        for (String input : List.of("NaN,NaN", "Infinity,10", "1e400,10", "91,10.7", "59.9,181")) {
            assertThatThrownBy(() -> geocoderService.geocodeIfNeeded(input))
                .as(input)
                .isInstanceOf(ValidationException.class);
        }
        assertThat(mockWebServer.getRequestCount()).isZero();
    }

    @Test
    @DisplayName("Should geocode when coordinate string is invalid")
    void geocodeIfNeeded_withInvalidCoordinates_shouldGeocodeInstead() {
        // Arrange
        String mockResponse = TestFixtures.createGeocoderResponse("Oslo S", 59.911, 10.748);
        mockWebServer.enqueue(new MockResponse.Builder()
            .code(200)
            .body(mockResponse).build());

        // Act
        Location location = geocoderService.geocodeIfNeeded("Oslo S");

        // Assert
        assertThat(location).isNotNull();
        assertThat(location.getPlace()).isEqualTo("Oslo S");
    }

    @Test
    @DisplayName("Should throw GeocodingException when no results found")
    void geocodeIfNeeded_withNoResults_shouldThrowGeocodingException() {
        // Arrange
        mockWebServer.enqueue(new MockResponse.Builder()
            .code(200)
            .body(TestFixtures.createEmptyGeocoderResponse()).build());

        // Act & Assert
        assertThatThrownBy(() -> geocoderService.geocodeIfNeeded("Unknown Place"))
            .isInstanceOf(GeocodingException.class)
            .hasMessageContaining("No locations found")
            .hasMessageContaining("Unknown Place");
    }

    @Test
    @DisplayName("Should extract coordinates from geocoder response")
    void geocodeIfNeeded_withPlaceName_shouldExtractCoordinates() {
        // Arrange
        String mockResponse = TestFixtures.createGeocoderResponse("Oslo S", 59.911076, 10.748128);
        mockWebServer.enqueue(new MockResponse.Builder()
            .code(200)
            .body(mockResponse).build());

        // Act
        Location location = geocoderService.geocodeIfNeeded("Oslo S");

        // Assert
        assertThat(location).isNotNull();
        assertThat(location.getPlace()).isEqualTo("Oslo S");
        assertThat(location.getLatitude()).isEqualTo(59.911076, within(0.0001));
        assertThat(location.getLongitude()).isEqualTo(10.748128, within(0.0001));
    }

    @Test
    @DisplayName("A stop hit keeps its NSR ID so the trip can route from the stop")
    void geocodeIfNeeded_withStopHit_shouldKeepStopId() {
        mockWebServer.enqueue(new MockResponse.Builder().code(200).body(stopResponse("NSR:StopPlace:63632")).build());

        Location location = geocoderService.geocodeIfNeeded("Hirtshals");

        assertThat(location.getStopId()).isEqualTo("NSR:StopPlace:63632");
        assertThat(location.hasCoordinates()).isTrue();
    }

    @Test
    @DisplayName("A hit that is not a stop has no stop ID")
    void geocodeIfNeeded_withAddressHit_shouldHaveNoStopId() {
        mockWebServer.enqueue(new MockResponse.Builder().code(200).body(stopResponse("OSM:TopographicPlace:286502513")).build());

        assertThat(geocoderService.geocodeIfNeeded("Christian Michelsens gate 4").getStopId()).isNull();
    }

    private static String stopResponse(String id) {
        return """
            {"type":"FeatureCollection","features":[{"type":"Feature",
              "geometry":{"type":"Point","coordinates":[9.974052,57.596282]},
              "properties":{"id":"%s","names":{"default":"Hirtshals Fjordlineterminalen"}}}]}
            """.formatted(id);
    }

    @Test
    @DisplayName("Should throw ValidationException for null location")
    void geocodeIfNeeded_withNullLocation_shouldThrowValidationException() {
        assertThatThrownBy(() -> geocoderService.geocodeIfNeeded(null))
            .isInstanceOf(ValidationException.class)
            .hasMessageContaining("location cannot be null or empty");
    }

    @Test
    @DisplayName("Should throw ValidationException for empty location")
    void geocodeIfNeeded_withEmptyLocation_shouldThrowValidationException() {
        assertThatThrownBy(() -> geocoderService.geocodeIfNeeded(""))
            .isInstanceOf(ValidationException.class)
            .hasMessageContaining("location cannot be null or empty");
    }

    @Test
    @DisplayName("Should handle coordinate string with spaces")
    void geocodeIfNeeded_withCoordinateStringWithSpaces_shouldParse() {
        // Act
        Location location = geocoderService.geocodeIfNeeded("59.911 , 10.748");

        // Assert
        assertThat(location).isNotNull();
        assertThat(location.getLatitude()).isEqualTo(59.911, within(0.001));
        assertThat(location.getLongitude()).isEqualTo(10.748, within(0.001));
    }

    // ==================== resolveStopId Tests ====================

    @Test
    @DisplayName("resolveStopId should return NSR:StopPlace ID directly if already provided")
    void resolveStopId_withNsrStopPlaceId_shouldReturnDirectly() {
        String nsrId = "NSR:StopPlace:337";
        String result = geocoderService.resolveStopId(nsrId);
        assertThat(result).isEqualTo(nsrId);
    }

    @Test
    @DisplayName("resolveStopId should return NSR:Quay ID directly if already provided")
    void resolveStopId_withNsrQuayId_shouldReturnDirectly() {
        String nsrId = "NSR:Quay:566";
        String result = geocoderService.resolveStopId(nsrId);
        assertThat(result).isEqualTo(nsrId);
    }

    @Test
    @DisplayName("resolveStopId should return SSR:StopPlace ID directly if already provided")
    void resolveStopId_withSsrStopPlaceId_shouldReturnDirectly() {
        String ssrId = "SSR:StopPlace:337";
        assertThat(geocoderService.resolveStopId(ssrId)).isEqualTo(ssrId);
        assertThat(mockWebServer.getRequestCount()).isZero();
    }

    @Test
    @DisplayName("resolveStopId should reject a malformed NSR ID without calling the geocoder")
    void resolveStopId_withMalformedNsrId_shouldThrowValidationException() {
        for (String id : List.of(
                "NSR:StopPlace:337\") { id } x: stopPlace(id: \"1",
                "NSR:StopPlace:337}",
                "NSR:Quay:abc",
                "NSR:StopPlace:",
                "SSR:Quay:abc")) {
            assertThatThrownBy(() -> geocoderService.resolveStopId(id))
                .as(id)
                .isInstanceOf(ValidationException.class);
        }
        assertThat(mockWebServer.getRequestCount()).isZero();
    }

    @Test
    @DisplayName("resolveStopId should geocode stop name and return ID")
    void resolveStopId_withStopName_shouldGeocodeAndReturnId() {
        // Arrange
        String mockResponse = TestFixtures.createGeocoderResponseWithId("Oslo S", "NSR:StopPlace:337", 59.911, 10.748);
        mockWebServer.enqueue(new MockResponse.Builder()
            .code(200)
            .body(mockResponse).build());

        // Act
        String result = geocoderService.resolveStopId("Oslo S");

        // Assert
        assertThat(result).isEqualTo("NSR:StopPlace:337");
    }

    @Test
    @DisplayName("resolveStopId should throw ValidationException for null input")
    void resolveStopId_withNullInput_shouldThrowValidationException() {
        assertThatThrownBy(() -> geocoderService.resolveStopId(null))
            .isInstanceOf(ValidationException.class)
            .hasMessageContaining("stop cannot be null or empty");
    }

    @Test
    @DisplayName("resolveStopId should throw ValidationException for empty input")
    void resolveStopId_withEmptyInput_shouldThrowValidationException() {
        assertThatThrownBy(() -> geocoderService.resolveStopId(""))
            .isInstanceOf(ValidationException.class)
            .hasMessageContaining("stop cannot be null or empty");
    }

    @Test
    @DisplayName("resolveStopId should throw GeocodingException when no ID found")
    void resolveStopId_withNoIdInResponse_shouldThrowGeocodingException() {
        // Arrange - response without id property
        String mockResponse = TestFixtures.createGeocoderResponse("Oslo S", 59.911, 10.748);
        mockWebServer.enqueue(new MockResponse.Builder()
            .code(200)
            .body(mockResponse).build());

        // Act & Assert
        assertThatThrownBy(() -> geocoderService.resolveStopId("Oslo S"))
            .isInstanceOf(GeocodingException.class)
            .hasMessageContaining("No stop ID found");
    }

    @Test
    @DisplayName("A stalled geocoder times out instead of holding the thread")
    void handleGeocodeRequest_stalledUpstream_timesOut() {
        GeocoderService impatient = new GeocoderService(
            mockWebServer.url("/geocoder").toString(), "test-client", Duration.ofMillis(200));
        mockWebServer.enqueue(new MockResponse.Builder().code(200).headersDelay(5, TimeUnit.SECONDS).body("{}").build());

        assertThatThrownBy(() -> impatient.handleGeocodeRequest("Oslo", 1))
            .isInstanceOf(GeocodingException.class)
            .hasRootCauseInstanceOf(HttpTimeoutException.class);
    }

    @Test
    @DisplayName("A geocoder response over the size limit fails, telling the model not to retry")
    void handleGeocodeRequest_oversizedResponse_shouldFailWithoutInvitingRetry() {
        mockWebServer.enqueue(new MockResponse.Builder().code(200)
            .body("x".repeat(UpstreamHttp.MAX_RESPONSE_BYTES + 1)).build());

        assertThatThrownBy(() -> geocoderService.handleGeocodeRequest("Oslo S", 5))
            .isInstanceOf(GeocodingException.class)
            .hasMessage(UpstreamHttp.TOO_LARGE_ADVICE);
    }
}
