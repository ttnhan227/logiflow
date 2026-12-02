package com.logiflow.server.controllers.maps;

import com.logiflow.server.controllers.maps.GpsTrackingController.LocationMessage;
import com.logiflow.server.repositories.trip_assignment.TripAssignmentRepository;
import com.logiflow.server.services.driver.DriverService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class GpsTrackingControllerTest {

    @Mock
    private SimpMessagingTemplate messagingTemplate;

    @Mock
    private DriverService driverService;

    private GpsTrackingController controller;

    @BeforeEach
    void setUp() {
        controller = new GpsTrackingController(messagingTemplate, driverService);
        GpsTrackingController.clearHistoryForTest();
    }

    private SimpMessageHeaderAccessor createHeaderAccessor(String driverId) {
        SimpMessageHeaderAccessor accessor = mock(SimpMessageHeaderAccessor.class);
        Map<String, Object> sessionAttributes = new HashMap<>();
        if (driverId != null) {
            sessionAttributes.put("userId", driverId);
        }
        when(accessor.getSessionAttributes()).thenReturn(sessionAttributes);
        return accessor;
    }

    @Test
    void receiveLocation_validCoordinates_broadcastsAndStoresLocation() {
        SimpMessageHeaderAccessor accessor = createHeaderAccessor("driver_42");
        LocationMessage input = new LocationMessage("spoofed_driver", "trip_100", 10.762622, 106.660172);

        LocationMessage result = controller.receiveLocation(input, accessor);

        assertNotNull(result);
        assertEquals("driver_42", result.getDriverId(), "Must override driver ID with authenticated session user");
        assertEquals("trip_100", result.getTripId());
        assertEquals(10.762622, result.getLatitude());
        assertEquals(106.660172, result.getLongitude());

        verify(messagingTemplate).convertAndSend(eq("/topic/trips/trip_100/location"), eq(result));

        LocationMessage latest = GpsTrackingController.getLatestLocation("driver_42", "trip_100");
        assertNotNull(latest);
        assertEquals(10.762622, latest.getLatitude());

        List<LocationMessage> history = GpsTrackingController.getLocationHistory("driver_42", "trip_100");
        assertEquals(1, history.size());
    }

    @Test
    void receiveLocation_invalidCoordinates_rejectsAndReturnsNull() {
        SimpMessageHeaderAccessor accessor = createHeaderAccessor("driver_42");

        // Latitude > 90
        LocationMessage invalidLat = new LocationMessage("driver_42", "trip_100", 95.0, 106.66);
        assertNull(controller.receiveLocation(invalidLat, accessor));

        // Longitude < -180
        LocationMessage invalidLng = new LocationMessage("driver_42", "trip_100", 10.0, -185.0);
        assertNull(controller.receiveLocation(invalidLng, accessor));

        // NaN coordinates
        LocationMessage nanCoord = new LocationMessage("driver_42", "trip_100", Double.NaN, 106.66);
        assertNull(controller.receiveLocation(nanCoord, accessor));

        verifyNoInteractions(messagingTemplate);
        assertTrue(GpsTrackingController.getLocationHistory("driver_42", "trip_100").isEmpty());
    }

    @Test
    void receiveLocation_unauthenticatedSession_returnsNull() {
        SimpMessageHeaderAccessor accessor = createHeaderAccessor(null);
        LocationMessage input = new LocationMessage("driver_anon", "trip_100", 10.76, 106.66);

        LocationMessage result = controller.receiveLocation(input, accessor);

        assertNull(result);
        verifyNoInteractions(messagingTemplate);
    }

    @Test
    void receiveLocation_invalidTripId_rejectsAndReturnsNull() {
        SimpMessageHeaderAccessor accessor = createHeaderAccessor("driver_42");

        // Path traversal / special characters
        LocationMessage traversalInput = new LocationMessage("driver_42", "../../../admin", 10.76, 106.66);
        assertNull(controller.receiveLocation(traversalInput, accessor));

        // Blank trip id
        LocationMessage blankInput = new LocationMessage("driver_42", "   ", 10.76, 106.66);
        assertNull(controller.receiveLocation(blankInput, accessor));

        // Null trip id
        LocationMessage nullInput = new LocationMessage("driver_42", null, 10.76, 106.66);
        assertNull(controller.receiveLocation(nullInput, accessor));

        verifyNoInteractions(messagingTemplate);
    }

    @Test
    void appendLocationHistory_boundsHistoryToMaxEntries() {
        String key = "driver_bound_trip_1";
        for (int i = 0; i < 110; i++) {
            GpsTrackingController.appendLocationHistory(key,
                new LocationMessage("driver_bound", "trip_1", 10.0 + (i * 0.001), 106.0 + (i * 0.001)));
        }

        List<LocationMessage> history = GpsTrackingController.getLocationHistory("driver_bound", "trip_1");
        assertEquals(GpsTrackingController.MAX_HISTORY_PER_TRIP, history.size(), "History size must be capped at 100");

        // First remaining item should be entry 10 (0..9 evicted)
        assertEquals(10.0 + (10 * 0.001), history.get(0).getLatitude(), 0.0001);
        // Last item should be entry 109
        assertEquals(10.0 + (109 * 0.001), history.get(99).getLatitude(), 0.0001);
    }

    @Test
    void receiveLocation_nonDriverRole_rejectsAndReturnsNull() {
        TripAssignmentRepository assignmentRepo = mock(TripAssignmentRepository.class);
        GpsTrackingController guardedController = new GpsTrackingController(messagingTemplate, driverService, assignmentRepo);

        SimpMessageHeaderAccessor accessor = mock(SimpMessageHeaderAccessor.class);
        Map<String, Object> attrs = new HashMap<>();
        attrs.put("userId", "cust_1");
        attrs.put("userRole", "CUSTOMER");
        when(accessor.getSessionAttributes()).thenReturn(attrs);

        LocationMessage result = guardedController.receiveLocation(new LocationMessage("cust_1", "10", 10.76, 106.66), accessor);

        assertNull(result);
        verifyNoInteractions(messagingTemplate, assignmentRepo);
    }

    @Test
    void receiveLocation_unassignedOrNonNumericTrip_rejectsAndReturnsNull() {
        TripAssignmentRepository assignmentRepo = mock(TripAssignmentRepository.class);
        when(assignmentRepo.existsActiveAssignment("driver_42", 99)).thenReturn(false);
        GpsTrackingController guardedController = new GpsTrackingController(messagingTemplate, driverService, assignmentRepo);

        SimpMessageHeaderAccessor accessor = mock(SimpMessageHeaderAccessor.class);
        Map<String, Object> attrs = new HashMap<>();
        attrs.put("userId", "driver_42");
        attrs.put("userRole", "DRIVER");
        when(accessor.getSessionAttributes()).thenReturn(attrs);

        assertNull(guardedController.receiveLocation(new LocationMessage("driver_42", "99", 10.76, 106.66), accessor));
        assertNull(guardedController.receiveLocation(new LocationMessage("driver_42", "trip_abc", 10.76, 106.66), accessor));

        verifyNoInteractions(messagingTemplate);
        assertNull(GpsTrackingController.getLatestLocation("driver_42", "99"));
    }

    @Test
    void receiveLocation_outOfOrderTimestamp_ignoredWithoutOverwritingOrBroadcasting() {
        SimpMessageHeaderAccessor accessor = createHeaderAccessor("driver_42");

        LocationMessage newer = new LocationMessage("driver_42", "trip_200", 10.7700, 106.7000, 2_000_000L);
        LocationMessage acceptedNewer = controller.receiveLocation(newer, accessor);
        assertNotNull(acceptedNewer);
        assertEquals(2_000_000L, acceptedNewer.getTimestampMs());

        // Older timestamp ping must be ignored: no state overwrite, no DB write, no broadcast
        LocationMessage stale = new LocationMessage("driver_42", "trip_200", 10.1111, 106.1111, 1_999_000L);
        assertNull(controller.receiveLocation(stale, accessor));

        LocationMessage latest = GpsTrackingController.getLatestLocation("driver_42", "trip_200");
        assertNotNull(latest);
        assertEquals(10.7700, latest.getLatitude());
        assertEquals(1, GpsTrackingController.getLocationHistory("driver_42", "trip_200").size());
        verify(messagingTemplate, times(1)).convertAndSend(eq("/topic/trips/trip_200/location"), any(LocationMessage.class));

        // Newer timestamp ping is accepted and updates latest
        LocationMessage newest = new LocationMessage("driver_42", "trip_200", 10.7800, 106.7100, 2_001_000L);
        assertNotNull(controller.receiveLocation(newest, accessor));
        assertEquals(10.7800, GpsTrackingController.getLatestLocation("driver_42", "trip_200").getLatitude());
        assertEquals(2, GpsTrackingController.getLocationHistory("driver_42", "trip_200").size());
    }

    @Test
    void evictExpiredAndExcessEntries_removesStaleAndOldestKeys() {
        SimpMessageHeaderAccessor accessor = createHeaderAccessor("driver_evict");

        assertNotNull(controller.receiveLocation(new LocationMessage("driver_evict", "trip_1", 10.1, 106.1, 1_000L), accessor));
        assertNotNull(controller.receiveLocation(new LocationMessage("driver_evict", "trip_2", 10.2, 106.2, 2_000L), accessor));
        assertNotNull(controller.receiveLocation(new LocationMessage("driver_evict", "trip_3", 10.3, 106.3, 50_000L), accessor));
        assertEquals(3, GpsTrackingController.getTrackedKeyCount());

        // Cap to 2 keys -> oldest (trip_1 @ 1_000L) evicted
        int excessEvicted = GpsTrackingController.evictExcessKeysIfNeeded(2);
        assertEquals(1, excessEvicted);
        assertEquals(2, GpsTrackingController.getTrackedKeyCount());
        assertNull(GpsTrackingController.getLatestLocation("driver_evict", "trip_1"));
        assertTrue(GpsTrackingController.getLocationHistory("driver_evict", "trip_1").isEmpty());
        assertNotNull(GpsTrackingController.getLatestLocation("driver_evict", "trip_2"));
        assertNotNull(GpsTrackingController.getLatestLocation("driver_evict", "trip_3"));

        // TTL sweep at now=60_000L with ttl=15_000L -> trip_2 (age 58s) evicted, trip_3 (age 10s) kept
        int ttlEvicted = GpsTrackingController.evictExpiredEntries(60_000L, 15_000L);
        assertEquals(1, ttlEvicted);
        assertEquals(1, GpsTrackingController.getTrackedKeyCount());
        assertNull(GpsTrackingController.getLatestLocation("driver_evict", "trip_2"));
        assertTrue(GpsTrackingController.getLocationHistory("driver_evict", "trip_2").isEmpty());
        assertNotNull(GpsTrackingController.getLatestLocation("driver_evict", "trip_3"));
    }
}
