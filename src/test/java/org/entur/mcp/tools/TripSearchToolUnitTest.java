package org.entur.mcp.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import org.entur.mcp.TestFixtures;
import org.entur.mcp.exception.GeocodingException;
import org.entur.mcp.exception.TripPlanningException;
import org.entur.mcp.exception.ValidationException;
import org.entur.mcp.metrics.ToolMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.entur.mcp.services.GeocoderService;
import org.entur.mcp.services.OtpSearchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.entur.mcp.TestFixtures.textOf;
import static org.entur.mcp.TestFixtures.uiMetaOf;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("TripSearchTool Unit Tests")
class TripSearchToolUnitTest {

    @Mock
    private OtpSearchService otpSearchService;

    @Mock
    private GeocoderService geocoderService;

    private TripSearchTool tripSearchTool;
    private ObjectMapper objectMapper;
    private SimpleMeterRegistry meterRegistry;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        tripSearchTool = new TripSearchTool(otpSearchService, geocoderService,
            new ToolMetrics(meterRegistry), "wss://test.example.com/vehicles",
            "test-vehicles-client");
        objectMapper = new ObjectMapper();
    }

    // ==================== Empty Result Advice ====================

    @Test
    @DisplayName("A timed search with nothing ahead of it says so, and says not to retry")
    void trip_withNoPatterns_shouldAdviseAgainstRetrying() throws Exception {
        // A bare empty array gives the model nothing to act on, so it re-issues the same
        // search and each retry renders another empty UI card.
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenReturn(new HashMap<>(Map.of("trip", Map.of("tripPatterns", List.of()))));

        Map<String, Object> payload = objectMapper.readValue(
            textOf(tripSearchTool.trip("Holmestrand", "Oslo lufthavn", "2026-08-20T03:15:00",
                                       null, 3, "nb", null)), Map.class);

        assertThat(payload).containsKey("noTripsFound");
        Map<String, Object> advice = (Map<String, Object>) payload.get("noTripsFound");
        assertThat(advice.get("retryWillNotHelp")).isEqualTo(true);
        assertThat((String) advice.get("advice"))
            .contains("Repeating this search returns the same result")
            .contains("none were found within the following 24 hours");
        assertThat(advice).doesNotContainKey("nextDepartureTime");
    }

    @Test
    @DisplayName("When the service found a next departure, the advice carries it")
    void trip_withNextDeparture_shouldOfferIt() throws Exception {
        Map<String, Object> response = new HashMap<>();
        response.put("trip", Map.of("tripPatterns", List.of()));
        response.put("nextDepartureTime", "2026-08-20T05:22:28+02:00");
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenReturn(response);

        Map<String, Object> payload = objectMapper.readValue(
            textOf(tripSearchTool.trip("Holmestrand", "Oslo lufthavn", "2026-08-20T03:15:00",
                                       null, 3, "nb", null)), Map.class);

        Map<String, Object> advice = (Map<String, Object>) payload.get("noTripsFound");
        assertThat(advice).containsEntry("nextDepartureTime", "2026-08-20T05:22:28+02:00");
        assertThat((String) advice.get("advice"))
            .contains("service resumes at 2026-08-20T05:22:28+02:00");
    }

    @Test
    @DisplayName("Advice for a search with no time given points at the route, not the clock")
    void trip_withNoPatternsAndNoTime_shouldAdviseAboutTheRoute() throws Exception {
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenReturn(new HashMap<>(Map.of("trip", Map.of("tripPatterns", List.of()))));

        Map<String, Object> payload = objectMapper.readValue(
            textOf(tripSearchTool.trip("A", "B", null, null, 3, "en", null)), Map.class);

        Map<String, Object> advice = (Map<String, Object>) payload.get("noTripsFound");
        assertThat((String) advice.get("advice"))
            .contains("no route appears to exist")
            .doesNotContain("no service runs then");
    }

    @Test
    @DisplayName("Advice names the stop a name resolved to, so a wrong pick can be corrected")
    void trip_withNoPatternsAndResolvedName_shouldNameTheStop() throws Exception {
        Map<String, Object> response = new HashMap<>();
        response.put("trip", Map.of("tripPatterns", List.of()));
        response.put("resolvedLocations", Map.of("to", Map.of(
            "name", "Hirtshals Color Line terminal", "stopId", "NSR:StopPlace:57958")));
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenReturn(response);

        Map<String, Object> payload = objectMapper.readValue(
            textOf(tripSearchTool.trip("NSR:StopPlace:57959", "Hirtshals Fjordline terminal",
                                       "2026-11-02T12:30:00", null, 3, "nb", null)), Map.class);

        Map<String, Object> advice = (Map<String, Object>) payload.get("noTripsFound");
        assertThat((String) advice.get("advice"))
            .contains("'to' resolved to Hirtshals Color Line terminal (NSR:StopPlace:57958)")
            .contains("look it up with geocode")
            .doesNotContain("The locations resolved");
        // The model needs the pick itself too, not only the advice
        assertThat(payload).containsKey("resolvedLocations");
    }

    @Test
    @DisplayName("A result with trips carries no advice")
    void trip_withPatterns_shouldNotAdvise() throws Exception {
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenReturn(new HashMap<>(Map.of(
                "trip", Map.of("tripPatterns", List.of(Map.of("duration", 600))))));

        Map<String, Object> payload = objectMapper.readValue(
            textOf(tripSearchTool.trip("Oslo S", "Asker", null, null, 3, "en", null)), Map.class);

        assertThat(payload).doesNotContainKey("noTripsFound");
    }

    // ==================== Trip Tool Success Tests ====================

    @Test
    @DisplayName("Trip tool should return valid JSON on success")
    void trip_withValidInputs_shouldReturnJSON() throws Exception {
        // Arrange
        Map<String, Object> mockResponse = new HashMap<>();
        mockResponse.put("trip", Map.of("tripPatterns", List.of()));

        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenReturn(mockResponse);

        // Act
        String result = textOf(tripSearchTool.trip("Oslo S", "Asker", null, null, 3, "en", null));

        // Assert
        assertThat(result).isNotNull();
        assertThat(result).contains("trip");
        assertThat(result).doesNotContain("error");

        // Verify it's valid JSON
        assertThatCode(() -> objectMapper.readTree(result))
            .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Trip tool should include vehiclesWsUrl in response")
    void trip_shouldIncludeVehiclesWsUrlInResponse() throws Exception {
        // Arrange
        Map<String, Object> mockResponse = new HashMap<>();
        mockResponse.put("trip", Map.of("tripPatterns", List.of()));
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenReturn(mockResponse);

        // Act
        String result = textOf(tripSearchTool.trip("Oslo S", "Asker", null, null, 3, "en", null));

        // Assert
        @SuppressWarnings("unchecked")
        Map<String, Object> parsed = objectMapper.readValue(result, Map.class);
        assertThat(parsed).containsKey("vehiclesWsUrl");
        assertThat(parsed.get("vehiclesWsUrl")).isEqualTo("wss://test.example.com/vehicles");
    }

    @Test
    @DisplayName("Trip tool should pass the public vehicles client name to the UI only")
    void trip_putsVehiclesClientNameInMetaOnly() throws Exception {
        Map<String, Object> mockResponse = new HashMap<>();
        mockResponse.put("trip", Map.of("tripPatterns", List.of()));
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenReturn(mockResponse);

        CallToolResult result = tripSearchTool.trip("Oslo S", "Asker", null, null, 3, "en", null);

        assertThat(textOf(result)).doesNotContain("vehiclesClientName");
        assertThat(uiMetaOf(result)).containsEntry("vehiclesClientName", "test-vehicles-client");
    }

    @Test
    @DisplayName("trip should keep geometry out of the model-facing content")
    void trip_movesGeometryToMeta() throws Exception {
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenReturn(TestFixtures.createTripResponseMapWithGeometry());

        CallToolResult result = tripSearchTool.trip("Oslo S", "Asker", null, null, 3, "en", null);

        assertThat(textOf(result)).doesNotContain("pointsOnLink");
        assertThat(textOf(result)).doesNotContain("intermediateEstimatedCalls");
        assertThat(textOf(result)).doesNotContain("presentation");
        assertThat(textOf(result)).contains("expectedStartTime");
        assertThat(textOf(result)).contains("serviceJourney");   // kept: powers buy-link
        assertThat(uiMetaOf(result))
            .containsKey("trip.tripPatterns[].legs[].pointsOnLink");
    }

    @Test
    @DisplayName("departures should keep line colours out of the model-facing content")
    void departures_movesPresentationToMeta() throws Exception {
        when(geocoderService.resolveStopId(anyString())).thenReturn("NSR:StopPlace:337");
        when(otpSearchService.handleDepartureBoardRequest(anyString(), any(), any(), any(), any()))
            .thenReturn(TestFixtures.createDeparturesResponseMapWithPresentation());

        CallToolResult result = tripSearchTool.departures("Oslo S", 10, null, null, null, "en");

        assertThat(textOf(result)).doesNotContain("presentation");
        assertThat(textOf(result)).contains("expectedDepartureTime");
        // stopPlace.id must survive extraction — departures-board.html reads it to build
        // currentParams.stop for the poll-departures auto-refresh loop.
        var stopPlaceNode = objectMapper.readTree(textOf(result)).at("/stopPlace/id");
        assertThat(stopPlaceNode.asText()).isEqualTo("NSR:StopPlace:337");
        assertThat(uiMetaOf(result)).containsKey(
            "stopPlace.arrivals[].serviceJourney.line.presentation");
        assertThat(uiMetaOf(result)).containsKey(
            "stopPlace.departures[].serviceJourney.line.presentation");
    }

    @Test
    @DisplayName("nearby-stops should keep line colours out but keep coordinates")
    void nearbyStops_movesPresentationToMetaButKeepsCoords() throws Exception {
        when(geocoderService.geocodeIfNeeded(anyString()))
            .thenReturn(TestFixtures.createOsloLocation());
        when(otpSearchService.handleNearbyStopsRequest(
                anyDouble(), anyDouble(), anyInt(), anyInt(), any()))
            .thenReturn(TestFixtures.createNearbyStopsResponseMapWithPresentation());

        CallToolResult result = tripSearchTool.nearbyStops("Oslo S", 500, 10, null, "en");

        assertThat(textOf(result)).doesNotContain("presentation");
        // kept: model reasons about distance — assert the actual nested field, not a substring
        // (the payload also carries a top-level query.latitude for the search origin, which
        // would make a substring match pass even if place-level coordinates were stripped)
        var placeNode = objectMapper.readTree(textOf(result)).at("/nearest/edges/0/node/place");
        assertThat(placeNode.get("latitude").asDouble()).isEqualTo(59.911491);
        assertThat(placeNode.get("longitude").asDouble()).isEqualTo(10.750500);
        assertThat(uiMetaOf(result)).containsKey(
            "nearest.edges[].node.place.estimatedCalls[].serviceJourney.line.presentation");
    }

    // ==================== Trip Tool Error Handling Tests ====================

    @Test
    @DisplayName("Trip tool should return error response on ValidationException")
    void trip_withValidationException_shouldReturnErrorResponse() throws Exception {
        // Arrange
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenThrow(new ValidationException("from", "from cannot be empty"));

        // Act
        String result = textOf(tripSearchTool.trip("", "Asker", null, null, 3, "en", null));

        // Assert
        assertThat(result).contains("VALIDATION_ERROR");
        assertThat(result).contains("from");
        assertThat(result).contains("from cannot be empty");

        Map<String, Object> errorMap = objectMapper.readValue(result, Map.class);
        assertThat(errorMap).containsEntry("error", "VALIDATION_ERROR");
        assertThat(errorMap).containsEntry("type", "ValidationException");
    }

    @Test
    @DisplayName("Trip tool should return error response on GeocodingException")
    void trip_withGeocodingException_shouldReturnErrorResponse() throws Exception {
        // Arrange
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenThrow(new GeocodingException("Unknown Place", "Location not found"));

        // Act
        String result = textOf(tripSearchTool.trip("Unknown Place", "Asker", null, null, 3, "en", null));

        // Assert
        assertThat(result).contains("GEOCODING_ERROR");
        assertThat(result).contains("Unknown Place");
        assertThat(result).contains("Location not found");

        Map<String, Object> errorMap = objectMapper.readValue(result, Map.class);
        assertThat(errorMap).containsEntry("error", "GEOCODING_ERROR");
        assertThat(errorMap).containsEntry("type", "GeocodingException");
    }

    @Test
    @DisplayName("Trip tool should return error response on TripPlanningException")
    void trip_withTripPlanningException_shouldReturnErrorResponse() throws Exception {
        // Arrange
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenThrow(new TripPlanningException("API unavailable"));

        // Act
        String result = textOf(tripSearchTool.trip("Oslo", "Asker", null, null, 3, "en", null));

        // Assert
        assertThat(result).contains("TRIP_PLANNING_ERROR");
        assertThat(result).contains("API unavailable");

        Map<String, Object> errorMap = objectMapper.readValue(result, Map.class);
        assertThat(errorMap).containsEntry("error", "TRIP_PLANNING_ERROR");
        assertThat(errorMap).containsEntry("type", "TripPlanningException");
    }

    @Test
    @DisplayName("Trip tool should return generic error on unexpected exception")
    void trip_withUnexpectedException_shouldReturnGenericError() throws Exception {
        // Arrange
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenThrow(new RuntimeException("connect to 10.0.0.7:8080 failed"));

        // Act
        String result = textOf(tripSearchTool.trip("Oslo", "Asker", null, null, 3, "en", null));

        // Assert
        assertThat(result).contains("ERROR");
        assertThat(result).contains("An unexpected error occurred");
        assertThat(result).doesNotContain("10.0.0.7");

        Map<String, Object> errorMap = objectMapper.readValue(result, Map.class);
        assertThat(errorMap).containsEntry("error", "ERROR");
        assertThat(errorMap).containsEntry("type", "Exception");
    }

    // ==================== Geocode Tool Success Tests ====================

    @Test
    @DisplayName("Geocode tool should return valid JSON on success")
    void geocode_withValidInput_shouldReturnJSON() throws Exception {
        // Arrange
        Map<String, Object> mockResponse = new HashMap<>();
        mockResponse.put("features", List.of(
            Map.of("properties", Map.of("names", Map.of("default", "Oslo S")))
        ));

        when(geocoderService.handleGeocodeRequest(anyString(), anyInt()))
            .thenReturn(mockResponse);

        // Act
        String result = tripSearchTool.geocode("Oslo S", 5);

        // Assert
        assertThat(result).isNotNull();
        assertThat(result).contains("features");
        assertThat(result).doesNotContain("error");

        // Verify it's valid JSON
        assertThatCode(() -> objectMapper.readTree(result))
            .doesNotThrowAnyException();
    }

    // ==================== Geocode Tool Error Handling Tests ====================

    @Test
    @DisplayName("Geocode tool should return error response on ValidationException")
    void geocode_withValidationException_shouldReturnErrorResponse() throws Exception {
        // Arrange
        when(geocoderService.handleGeocodeRequest(anyString(), anyInt()))
            .thenThrow(new ValidationException("text", "text cannot be empty"));

        // Act
        String result = tripSearchTool.geocode("", 5);

        // Assert
        assertThat(result).contains("VALIDATION_ERROR");
        assertThat(result).contains("text");

        Map<String, Object> errorMap = objectMapper.readValue(result, Map.class);
        assertThat(errorMap).containsEntry("error", "VALIDATION_ERROR");
    }

    @Test
    @DisplayName("Geocode tool should return error response on GeocodingException")
    void geocode_withGeocodingException_shouldReturnErrorResponse() throws Exception {
        // Arrange
        when(geocoderService.handleGeocodeRequest(anyString(), anyInt()))
            .thenThrow(new GeocodingException("test", "Geocoding failed"));

        // Act
        String result = tripSearchTool.geocode("test", 5);

        // Assert
        assertThat(result).contains("GEOCODING_ERROR");
        assertThat(result).contains("Geocoding failed");

        Map<String, Object> errorMap = objectMapper.readValue(result, Map.class);
        assertThat(errorMap).containsEntry("error", "GEOCODING_ERROR");
    }

    @Test
    @DisplayName("Geocode tool should return generic error on unexpected exception")
    void geocode_withUnexpectedException_shouldReturnGenericError() throws Exception {
        // Arrange
        when(geocoderService.handleGeocodeRequest(anyString(), anyInt()))
            .thenThrow(new RuntimeException("connect to 10.0.0.7:8080 failed"));

        // Act
        String result = tripSearchTool.geocode("test", 5);

        // Assert
        assertThat(result).contains("ERROR");
        assertThat(result).contains("An unexpected error occurred");
        assertThat(result).doesNotContain("10.0.0.7");

        Map<String, Object> errorMap = objectMapper.readValue(result, Map.class);
        assertThat(errorMap).containsEntry("error", "ERROR");
    }


    // ==================== Error Serialization Tests ====================

    @Test
    @DisplayName("Should serialize all error response types to valid JSON")
    void errorResponses_shouldSerializeCorrectly() throws Exception {
        // This test verifies the toErrorJson method works for all error types
        // by triggering different exceptions

        // Note: ValidationException from OtpSearchService actually validates before calling
        // the mocked method, so we test with invalid input that passes to the service

        // Geocoding error
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenThrow(new GeocodingException("test", "test message"));

        String geocodingResult = textOf(tripSearchTool.trip("from", "to", null, null, 3, "en", null));
        assertThatCode(() -> objectMapper.readValue(geocodingResult, Map.class))
            .doesNotThrowAnyException();
        assertThat(geocodingResult).contains("GEOCODING_ERROR");

        // Reset the mock to avoid interference with next mock setup
        reset(otpSearchService);

        // Trip planning error
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenThrow(new TripPlanningException("test message"));

        String tripResult = textOf(tripSearchTool.trip("from", "to", null, null, 3, "en", null));
        assertThatCode(() -> objectMapper.readValue(tripResult, Map.class))
            .doesNotThrowAnyException();
        assertThat(tripResult).contains("TRIP_PLANNING_ERROR");
    }

    // ==================== Departures Tool Success Tests ====================

    @Test
    @DisplayName("Departures tool should return valid JSON on success")
    void departures_withValidInputs_shouldReturnJSON() throws Exception {
        // Arrange
        when(geocoderService.resolveStopId(anyString()))
            .thenReturn("NSR:StopPlace:337");

        Map<String, Object> mockResponse = new HashMap<>();
        mockResponse.put("stopPlace", Map.of(
            "id", "NSR:StopPlace:337",
            "name", "Oslo S",
            "estimatedCalls", List.of()
        ));

        when(otpSearchService.handleDepartureBoardRequest(anyString(), any(), any(), any(), any()))
            .thenReturn(mockResponse);

        // Act
        String result = textOf(tripSearchTool.departures("Oslo S", 10, null, null, null, "en"));

        // Assert
        assertThat(result).isNotNull();
        assertThat(result).contains("stopPlace");
        assertThat(result).doesNotContain("error");

        // Verify it's valid JSON
        assertThatCode(() -> objectMapper.readTree(result))
            .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Departures tool should work with NSR ID directly")
    void departures_withNsrId_shouldReturnJSON() throws Exception {
        // Arrange
        when(geocoderService.resolveStopId("NSR:StopPlace:337"))
            .thenReturn("NSR:StopPlace:337");

        Map<String, Object> mockResponse = new HashMap<>();
        mockResponse.put("stopPlace", Map.of(
            "id", "NSR:StopPlace:337",
            "name", "Oslo S",
            "estimatedCalls", List.of()
        ));

        when(otpSearchService.handleDepartureBoardRequest(anyString(), any(), any(), any(), any()))
            .thenReturn(mockResponse);

        // Act
        String result = textOf(tripSearchTool.departures("NSR:StopPlace:337", 10, null, null, null, "en"));

        // Assert
        assertThat(result).isNotNull();
        assertThat(result).contains("stopPlace");
        assertThat(result).doesNotContain("error");
    }

    // ==================== Departures Tool Error Handling Tests ====================

    @Test
    @DisplayName("Departures tool should return error on geocoding failure")
    void departures_withGeocodingError_shouldReturnErrorResponse() throws Exception {
        // Arrange
        when(geocoderService.resolveStopId(anyString()))
            .thenThrow(new GeocodingException("Unknown Stop", "Location not found"));

        // Act
        String result = textOf(tripSearchTool.departures("Unknown Stop", 10, null, null, null, "en"));

        // Assert
        assertThat(result).contains("GEOCODING_ERROR");
        assertThat(result).contains("Unknown Stop");
        assertThat(result).contains("Location not found");

        Map<String, Object> errorMap = objectMapper.readValue(result, Map.class);
        assertThat(errorMap).containsEntry("error", "GEOCODING_ERROR");
        assertThat(errorMap).containsEntry("type", "GeocodingException");
    }

    @Test
    @DisplayName("Departures tool should return error on validation failure")
    void departures_withValidationError_shouldReturnErrorResponse() throws Exception {
        // Arrange
        when(geocoderService.resolveStopId(anyString()))
            .thenThrow(new ValidationException("stop", "stop cannot be null or empty"));

        // Act
        String result = textOf(tripSearchTool.departures("", 10, null, null, null, "en"));

        // Assert
        assertThat(result).contains("VALIDATION_ERROR");
        assertThat(result).contains("stop");

        Map<String, Object> errorMap = objectMapper.readValue(result, Map.class);
        assertThat(errorMap).containsEntry("error", "VALIDATION_ERROR");
        assertThat(errorMap).containsEntry("type", "ValidationException");
    }

    @Test
    @DisplayName("Departures tool should return error on trip planning exception")
    void departures_withTripPlanningException_shouldReturnErrorResponse() throws Exception {
        // Arrange
        when(geocoderService.resolveStopId(anyString()))
            .thenReturn("NSR:StopPlace:337");

        when(otpSearchService.handleDepartureBoardRequest(anyString(), any(), any(), any(), any()))
            .thenThrow(new TripPlanningException("API unavailable"));

        // Act
        String result = textOf(tripSearchTool.departures("Oslo S", 10, null, null, null, "en"));

        // Assert
        assertThat(result).contains("TRIP_PLANNING_ERROR");
        assertThat(result).contains("API unavailable");

        Map<String, Object> errorMap = objectMapper.readValue(result, Map.class);
        assertThat(errorMap).containsEntry("error", "TRIP_PLANNING_ERROR");
        assertThat(errorMap).containsEntry("type", "TripPlanningException");
    }

    @Test
    @DisplayName("Departures tool should return generic error on unexpected exception")
    void departures_withUnexpectedException_shouldReturnGenericError() throws Exception {
        // Arrange
        when(geocoderService.resolveStopId(anyString()))
            .thenThrow(new RuntimeException("connect to 10.0.0.7:8080 failed"));

        // Act
        String result = textOf(tripSearchTool.departures("Oslo S", 10, null, null, null, "en"));

        // Assert
        assertThat(result).contains("ERROR");
        assertThat(result).contains("An unexpected error occurred");
        assertThat(result).doesNotContain("10.0.0.7");

        Map<String, Object> errorMap = objectMapper.readValue(result, Map.class);
        assertThat(errorMap).containsEntry("error", "ERROR");
        assertThat(errorMap).containsEntry("type", "Exception");
    }

    // ==================== Alerts Tool Tests ====================

    @Test
    @DisplayName("Alerts tool should return valid JSON containing situations on success")
    void alerts_withNoFilters_shouldReturnSituationsJSON() throws Exception {
        when(otpSearchService.handleSituationsRequest(null, null))
            .thenReturn(Map.of("situations", List.of(
                Map.of("id", "TST:SituationNumber:123", "severity", "normal")
            )));

        String result = tripSearchTool.alerts(null, null);

        assertThat(result).contains("situations");
        assertThat(result).contains("TST:SituationNumber:123");
        assertThat(result).doesNotContain("error");
        assertThatCode(() -> objectMapper.readTree(result)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Alerts tool should pass severity list to service")
    void alerts_withSeverityFilter_shouldPassToService() throws Exception {
        List<String> severities = List.of("normal", "severe");
        when(otpSearchService.handleSituationsRequest(severities, null))
            .thenReturn(Map.of("situations", List.of()));

        String result = tripSearchTool.alerts(severities, null);

        assertThat(result).contains("situations");
        assertThatCode(() -> objectMapper.readTree(result)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Alerts tool should return TRIP_PLANNING_ERROR on TripPlanningException")
    void alerts_withTripPlanningException_shouldReturnErrorResponse() throws Exception {
        when(otpSearchService.handleSituationsRequest(any(), any()))
            .thenThrow(new TripPlanningException("Situations API unavailable"));

        String result = tripSearchTool.alerts(null, null);

        assertThat(result).contains("TRIP_PLANNING_ERROR");
        assertThat(result).contains("Situations API unavailable");
        Map<String, Object> errorMap = objectMapper.readValue(result, Map.class);
        assertThat(errorMap).containsEntry("error", "TRIP_PLANNING_ERROR");
        assertThat(errorMap).containsEntry("type", "TripPlanningException");
    }

    @Test
    @DisplayName("Alerts tool should return generic ERROR on unexpected exception")
    void alerts_withUnexpectedException_shouldReturnGenericError() throws Exception {
        when(otpSearchService.handleSituationsRequest(any(), any()))
            .thenThrow(new RuntimeException("connect to 10.0.0.7:8080 failed"));

        String result = tripSearchTool.alerts(null, null);

        assertThat(result).contains("ERROR");
        assertThat(result).contains("An unexpected error occurred");
        assertThat(result).doesNotContain("10.0.0.7");
        Map<String, Object> errorMap = objectMapper.readValue(result, Map.class);
        assertThat(errorMap).containsEntry("error", "ERROR");
        assertThat(errorMap).containsEntry("type", "Exception");
    }

    @Test
    @DisplayName("Alerts tool should return VALIDATION_ERROR on invalid severity")
    void alerts_withInvalidSeverity_shouldReturnValidationError() throws Exception {
        when(otpSearchService.handleSituationsRequest(List.of("invalidSeverity"), null))
            .thenThrow(new ValidationException("severities", "Invalid severities"));

        String result = tripSearchTool.alerts(List.of("invalidSeverity"), null);

        Map<String, Object> errorMap = objectMapper.readValue(result, Map.class);
        assertThat(errorMap).containsEntry("error", "VALIDATION_ERROR");
        assertThat(errorMap).containsEntry("type", "ValidationException");
    }

    // ==================== Nearby Stops Tool Tests ====================

    @Test
    @DisplayName("nearby-stops tool should return JSON with nearest data and query metadata")
    void nearbyStops_withValidLocation_shouldReturnJSON() throws Exception {
        when(geocoderService.geocodeIfNeeded("Oslo S"))
            .thenReturn(new org.entur.mcp.model.Location("Oslo S", 59.911, 10.748));
        when(otpSearchService.handleNearbyStopsRequest(59.911, 10.748, 500, 10, null))
            .thenReturn(Map.of("nearest", Map.of("edges", List.of())));

        String result = textOf(tripSearchTool.nearbyStops("Oslo S", null, null, null, "en"));

        assertThat(result).contains("nearest");
        assertThat(result).contains("query");
        assertThatCode(() -> objectMapper.readTree(result)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("nearby-stops tool should include location metadata in response")
    void nearbyStops_shouldIncludeQueryMetadata() throws Exception {
        when(geocoderService.geocodeIfNeeded("Oslo S"))
            .thenReturn(new org.entur.mcp.model.Location("Oslo S", 59.911, 10.748));
        when(otpSearchService.handleNearbyStopsRequest(anyDouble(), anyDouble(), anyInt(), anyInt(), any()))
            .thenReturn(Map.of("nearest", Map.of("edges", List.of())));

        String result = textOf(tripSearchTool.nearbyStops("Oslo S", 300, null, null, "en"));

        @SuppressWarnings("unchecked")
        Map<String, Object> parsed = objectMapper.readValue(result, Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> query = (Map<String, Object>) parsed.get("query");
        assertThat(query).containsKey("location");
        assertThat(query).containsKey("latitude");
        assertThat(query).containsKey("longitude");
        assertThat(query).containsKey("radiusMeters");
        assertThat(query.get("radiusMeters")).isEqualTo(300);
    }

    @Test
    @DisplayName("nearby-stops tool should return GEOCODING_ERROR when geocoding fails")
    void nearbyStops_withGeocodingFailure_shouldReturnErrorResponse() throws Exception {
        when(geocoderService.geocodeIfNeeded("Unknown Place"))
            .thenThrow(new GeocodingException("Unknown Place", "Location not found"));

        String result = textOf(tripSearchTool.nearbyStops("Unknown Place", null, null, null, "en"));

        assertThat(result).contains("GEOCODING_ERROR");
        Map<String, Object> errorMap = objectMapper.readValue(result, Map.class);
        assertThat(errorMap).containsEntry("error", "GEOCODING_ERROR");
        assertThat(errorMap).containsEntry("type", "GeocodingException");
    }

    @Test
    @DisplayName("nearby-stops tool should return TRIP_PLANNING_ERROR on service failure")
    void nearbyStops_withServiceFailure_shouldReturnErrorResponse() throws Exception {
        when(geocoderService.geocodeIfNeeded(anyString()))
            .thenReturn(new org.entur.mcp.model.Location("Oslo S", 59.911, 10.748));
        when(otpSearchService.handleNearbyStopsRequest(anyDouble(), anyDouble(), anyInt(), anyInt(), any()))
            .thenThrow(new TripPlanningException("API unavailable"));

        String result = textOf(tripSearchTool.nearbyStops("Oslo S", null, null, null, "en"));

        assertThat(result).contains("TRIP_PLANNING_ERROR");
        Map<String, Object> errorMap = objectMapper.readValue(result, Map.class);
        assertThat(errorMap).containsEntry("error", "TRIP_PLANNING_ERROR");
        assertThat(errorMap).containsEntry("type", "TripPlanningException");
    }

    @Test
    @DisplayName("nearby-stops tool should return VALIDATION_ERROR when location is blank")
    void nearbyStops_withBlankLocation_shouldReturnValidationError() throws Exception {
        String result = textOf(tripSearchTool.nearbyStops("", null, null, null, "en"));

        Map<String, Object> errorMap = objectMapper.readValue(result, Map.class);
        assertThat(errorMap).containsEntry("error", "VALIDATION_ERROR");
        assertThat(errorMap).containsEntry("type", "ValidationException");
    }

    // ==================== Language Parameter Tests ====================

    @Test
    @DisplayName("Trip tool should include normalized language in response JSON")
    void trip_withValidLanguage_shouldIncludeLanguageInResponse() throws Exception {
        Map<String, Object> mockResponse = new HashMap<>();
        mockResponse.put("trip", Map.of("tripPatterns", List.of()));
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenReturn(mockResponse);

        String result = textOf(tripSearchTool.trip("Oslo S", "Asker", null, null, 3, "nb", null));

        Map<String, Object> parsed = objectMapper.readValue(result, Map.class);
        assertThat(parsed).containsEntry("language", "nb");
    }

    @Test
    @DisplayName("Trip tool should fall back to 'en' for unknown language code")
    void trip_withUnknownLanguage_shouldFallBackToEn() throws Exception {
        Map<String, Object> mockResponse = new HashMap<>();
        mockResponse.put("trip", Map.of("tripPatterns", List.of()));
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenReturn(mockResponse);

        String result = textOf(tripSearchTool.trip("Oslo S", "Asker", null, null, 3, "fr", null));

        Map<String, Object> parsed = objectMapper.readValue(result, Map.class);
        assertThat(parsed).containsEntry("language", "en");
    }

    @Test
    @DisplayName("Trip tool should fall back to 'en' for null language")
    void trip_withNullLanguage_shouldFallBackToEn() throws Exception {
        Map<String, Object> mockResponse = new HashMap<>();
        mockResponse.put("trip", Map.of("tripPatterns", List.of()));
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenReturn(mockResponse);

        String result = textOf(tripSearchTool.trip("Oslo S", "Asker", null, null, 3, null, null));

        Map<String, Object> parsed = objectMapper.readValue(result, Map.class);
        assertThat(parsed).containsEntry("language", "en");
    }

    @Test
    @DisplayName("Departures tool should include normalized language in response JSON")
    void departures_withValidLanguage_shouldIncludeLanguageInResponse() throws Exception {
        when(geocoderService.resolveStopId(anyString())).thenReturn("NSR:StopPlace:337");
        Map<String, Object> mockResponse = new HashMap<>();
        mockResponse.put("stopPlace", Map.of("id", "NSR:StopPlace:337", "name", "Oslo S", "estimatedCalls", List.of()));
        when(otpSearchService.handleDepartureBoardRequest(anyString(), any(), any(), any(), any()))
            .thenReturn(mockResponse);

        String result = textOf(tripSearchTool.departures("Oslo S", 10, null, null, null, "nb"));

        Map<String, Object> parsed = objectMapper.readValue(result, Map.class);
        assertThat(parsed).containsEntry("language", "nb");
    }

    @Test
    @DisplayName("NearbyStops tool should include normalized language in response JSON")
    void nearbyStops_withValidLanguage_shouldIncludeLanguageInResponse() throws Exception {
        when(geocoderService.geocodeIfNeeded("Oslo S"))
            .thenReturn(new org.entur.mcp.model.Location("Oslo S", 59.911, 10.748));
        when(otpSearchService.handleNearbyStopsRequest(anyDouble(), anyDouble(), anyInt(), anyInt(), any()))
            .thenReturn(Map.of("nearest", Map.of("edges", List.of())));

        String result = textOf(tripSearchTool.nearbyStops("Oslo S", null, null, null, "nn"));

        Map<String, Object> parsed = objectMapper.readValue(result, Map.class);
        assertThat(parsed).containsEntry("language", "nn");
    }

    // ==================== Metrics ====================

    private double toolCalls(String tool, String outcome) {
        var timer = meterRegistry.find(ToolMetrics.TOOL_CALLS)
            .tag("tool", tool).tag("outcome", outcome).timer();
        return timer == null ? 0 : timer.count();
    }

    @Test
    @DisplayName("A trip with results counts as ok, tagged with tool, language and client type")
    void trip_metrics_ok() {
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenReturn(new HashMap<>(Map.of("trip", Map.of("tripPatterns", List.of(Map.of())))));

        tripSearchTool.trip("Oslo S", "NSR:StopPlace:337", null, null, 3, "nb", List.of("rail"));

        var timer = meterRegistry.find(ToolMetrics.TOOL_CALLS)
            .tags("tool", "trip", "outcome", "ok", "language", "nb", "client_type", "unknown").timer();
        assertThat(timer).isNotNull();
        assertThat(timer.count()).isEqualTo(1);
        assertThat(meterRegistry.find(ToolMetrics.TRIP_LOCATIONS)
            .tags("field", "from", "kind", "name").counter().count()).isEqualTo(1);
        assertThat(meterRegistry.find(ToolMetrics.TRIP_LOCATIONS)
            .tags("field", "to", "kind", "stop_id").counter().count()).isEqualTo(1);
        assertThat(meterRegistry.find(ToolMetrics.TRIP_SEARCHES)
            .tags("tool", "trip", "time", "now", "modes_filtered", "true", "next_departure", "not_run")
            .counter().count()).isEqualTo(1);
    }

    @Test
    @DisplayName("An empty departure-timed trip records no_results and whether a next departure was found")
    void trip_metrics_noResultsWithNextDeparture() {
        Map<String, Object> response = new HashMap<>();
        response.put("trip", Map.of("tripPatterns", List.of()));
        response.put("nextDepartureTime", "2026-08-20T05:22:28+02:00");
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenReturn(response);

        tripSearchTool.trip("59.9,10.7", "Asker", "2026-08-20T03:15:00", null, 3, "en", null);

        assertThat(toolCalls("trip", "no_results")).isEqualTo(1);
        assertThat(meterRegistry.find(ToolMetrics.TRIP_LOCATIONS)
            .tags("field", "from", "kind", "coordinates").counter().count()).isEqualTo(1);
        assertThat(meterRegistry.find(ToolMetrics.TRIP_SEARCHES)
            .tags("time", "departure", "modes_filtered", "false", "next_departure", "found")
            .counter().count()).isEqualTo(1);
    }

    @Test
    @DisplayName("poll-trip is counted as its own tool, not as trip")
    void pollTrip_metrics_countedSeparately() {
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenReturn(new HashMap<>(Map.of("trip", Map.of("tripPatterns", List.of(Map.of())))));

        tripSearchTool.pollTrip("A", "B", null, null, 3, "en", null);

        assertThat(toolCalls("poll-trip", "ok")).isEqualTo(1);
        assertThat(toolCalls("trip", "ok")).isZero();
    }

    @Test
    @DisplayName("Failures are counted by kind")
    void metrics_failuresByKind() {
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenThrow(new GeocodingException("Nowhere", "No locations found for: Nowhere"));
        when(geocoderService.resolveStopId(anyString()))
            .thenThrow(new TripPlanningException("Trip planning API returned status 502"));

        tripSearchTool.trip("Nowhere", "B", null, null, 3, "en", null);
        tripSearchTool.departures("Oslo S", 5, null, 60, null, "en");

        assertThat(toolCalls("trip", "geocoding_error")).isEqualTo(1);
        assertThat(toolCalls("departures", "upstream_error")).isEqualTo(1);
    }

    @Test
    @DisplayName("No tag carries what the user typed")
    void metrics_neverTagUserInput() {
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenReturn(new HashMap<>(Map.of("trip", Map.of("tripPatterns", List.of(Map.of())))));

        tripSearchTool.trip("Storgata 1, Oslo", "Karl Johans gate 22", null, null, 3, "xx", null);

        meterRegistry.getMeters().forEach(meter -> meter.getId().getTags().forEach(tag ->
            assertThat(tag.getValue()).doesNotContain("Storgata", "Karl Johans", "xx")));
    }

    @Test
    @DisplayName("An unknown language is tagged other, not counted as the en it falls back to")
    void metrics_unknownLanguageIsOther() {
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenReturn(new HashMap<>(Map.of("trip", Map.of("tripPatterns", List.of(Map.of())))));

        tripSearchTool.trip("A", "B", null, null, 3, "sv", null);

        assertThat(meterRegistry.find(ToolMetrics.TOOL_CALLS)
            .tags("tool", "trip", "language", "other").timer()).isNotNull();
    }

    @Test
    @DisplayName("Rejected trip calls count in neither trip meter, so the two stay comparable")
    void metrics_rejectedTripCountsInNoTripMeter() {
        when(otpSearchService.handleTripRequest(anyString(), anyString(), any(), any(), any(), any()))
            .thenThrow(new ValidationException("from", "from cannot be null or empty"));

        tripSearchTool.trip(" ", "B", null, null, 3, "en", null);

        assertThat(toolCalls("trip", "validation_error")).isEqualTo(1);
        assertThat(meterRegistry.find(ToolMetrics.TRIP_LOCATIONS).counters()).isEmpty();
        assertThat(meterRegistry.find(ToolMetrics.TRIP_SEARCHES).counters()).isEmpty();
    }
}
