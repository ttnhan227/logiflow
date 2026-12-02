/**
 * WebSocket controller for real-time GPS tracking.
 *
 * Usage:
 *   - Client connects to ws://localhost:8080/ws/tracking?token=JWT (STOMP)
 *   - Sends LocationMessage to /app/tracking
 *   - Receives broadcast updates from /topic/locations
 *
 * LocationMessage fields: driverId (ignored, set by backend), tripId, latitude, longitude
 *
 * Updates both in-memory storage (real-time) and database (consistency).
 *
 * See also: /api/maps/gps/latest and /api/maps/gps/history for REST access.
 */
package com.logiflow.server.controllers.maps;

import com.logiflow.server.repositories.trip_assignment.TripAssignmentRepository;
import com.logiflow.server.services.driver.DriverService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.handler.annotation.SendTo;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Controller;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Controller
public class GpsTrackingController {
    private static final Logger log = LoggerFactory.getLogger(GpsTrackingController.class);

    private final SimpMessagingTemplate messagingTemplate;
    private final DriverService driverService;
    private final TripAssignmentRepository tripAssignmentRepository;

    @Autowired
    public GpsTrackingController(
            SimpMessagingTemplate messagingTemplate,
            DriverService driverService,
            TripAssignmentRepository tripAssignmentRepository) {
        this.messagingTemplate = messagingTemplate;
        this.driverService = driverService;
        this.tripAssignmentRepository = tripAssignmentRepository;
    }

    public GpsTrackingController(SimpMessagingTemplate messagingTemplate, DriverService driverService) {
        this(messagingTemplate, driverService, null);
    }
    public static final int MAX_HISTORY_PER_TRIP = 100;
    public static final int MAX_TRACKED_KEYS = 5_000;
    public static final long ENTRY_TTL_MS = 2L * 60L * 60L * 1000L; // 2 hours

    // In-memory storage for latest driver/trip locations: driverId_tripId -> LocationMessage
    private static final Map<String, LocationMessage> latestLocations = new ConcurrentHashMap<>();
    // In-memory storage for location history: driverId_tripId -> List<LocationMessage>
    private static final Map<String, java.util.List<LocationMessage>> locationHistory = new ConcurrentHashMap<>();
    // In-memory monotonic timestamp tracker: driverId_tripId -> last accepted epoch ms
    private static final Map<String, Long> latestTimestamps = new ConcurrentHashMap<>();

    public static boolean isValidCoordinate(double latitude, double longitude) {
        if (Double.isNaN(latitude) || Double.isInfinite(latitude) ||
            Double.isNaN(longitude) || Double.isInfinite(longitude)) {
            return false;
        }
        return latitude >= -90.0 && latitude <= 90.0 && longitude >= -180.0 && longitude <= 180.0;
    }

    public static boolean isValidTripId(String tripId) {
        return tripId != null && !tripId.isBlank() && tripId.matches("^[a-zA-Z0-9_-]{1,64}$");
    }

    public static void appendLocationHistory(String key, LocationMessage message) {
        locationHistory.compute(key, (k, list) -> {
            if (list == null) {
                list = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
            }
            synchronized (list) {
                if (list.size() >= MAX_HISTORY_PER_TRIP) {
                    list.remove(0);
                }
                list.add(message);
            }
            return list;
        });
    }

    public static void clearHistoryForTest() {
        latestLocations.clear();
        locationHistory.clear();
        latestTimestamps.clear();
    }

    public static int getTrackedKeyCount() {
        return latestLocations.size();
    }

    @Scheduled(fixedDelay = 15L * 60L * 1000L)
    public void scheduledEvictExpiredEntries() {
        int evicted = evictExpiredEntries(System.currentTimeMillis(), ENTRY_TTL_MS);
        if (evicted > 0) {
            log.debug("Evicted {} expired GPS cache entries", evicted);
        }
    }

    public static int evictExpiredEntries(long nowEpochMs, long ttlMs) {
        int evicted = 0;
        for (Map.Entry<String, Long> entry : latestTimestamps.entrySet()) {
            Long ts = entry.getValue();
            if (ts != null && (nowEpochMs - ts) > ttlMs) {
                if (latestTimestamps.remove(entry.getKey(), ts)) {
                    latestLocations.remove(entry.getKey());
                    locationHistory.remove(entry.getKey());
                    evicted++;
                }
            }
        }
        return evicted;
    }

    public static int evictExcessKeysIfNeeded(int maxKeys) {
        if (maxKeys < 0 || latestTimestamps.size() <= maxKeys) {
            return 0;
        }
        List<Map.Entry<String, Long>> snapshot = new ArrayList<>(latestTimestamps.entrySet());
        snapshot.sort(Comparator.comparingLong(e -> e.getValue() != null ? e.getValue() : Long.MIN_VALUE));
        int toRemove = snapshot.size() - maxKeys;
        int evicted = 0;
        for (int i = 0; i < toRemove && i < snapshot.size(); i++) {
            Map.Entry<String, Long> entry = snapshot.get(i);
            if (latestTimestamps.remove(entry.getKey(), entry.getValue())) {
                latestLocations.remove(entry.getKey());
                locationHistory.remove(entry.getKey());
                evicted++;
            }
        }
        return evicted;
    }

    @MessageMapping("/tracking") // Client sends to /app/tracking
    @SendTo("/topic/locations")  // Broadcast to /topic/locations
    public LocationMessage receiveLocation(LocationMessage message, SimpMessageHeaderAccessor headerAccessor) {
        log.debug("GPS WebSocket message received: {}", message);

        // Get authenticated driverId and role from session attributes (set by JwtHandshakeInterceptor / StompAuthChannelInterceptor)
        Map<String, Object> attrs = headerAccessor != null ? headerAccessor.getSessionAttributes() : null;
        String driverId = attrs != null && attrs.get("userId") instanceof String u ? u : null;
        String userRole = attrs != null && attrs.get("userRole") instanceof String r ? r : null;
        log.debug("Authenticated driverId from session: {}, role: {}", driverId, userRole);

        if (userRole != null && !"DRIVER".equalsIgnoreCase(userRole)) {
            log.warn("Rejected GPS update from non-DRIVER role: user={}, role={}", driverId, userRole);
            return null;
        }

        if (driverId != null && message != null && isValidTripId(message.getTripId())) {
            if (tripAssignmentRepository != null) {
                Integer numericTripId = parseNumericTripId(message.getTripId());
                if (numericTripId == null || !tripAssignmentRepository.existsActiveAssignment(driverId, numericTripId)) {
                    log.warn("Rejected GPS update for unassigned trip - driver: {}, tripId: {}",
                            driverId, message.getTripId());
                    return null;
                }
            }
            if (!isValidCoordinate(message.getLatitude(), message.getLongitude())) {
                log.warn("Invalid GPS coordinates received - driver: {}, lat: {}, lng: {}",
                    driverId, message.getLatitude(), message.getLongitude());
                return null;
            }

            log.debug("Processing GPS update - driver: {}, trip: {}, lat: {}, lng: {}",
                driverId, message.getTripId(), message.getLatitude(), message.getLongitude());

            // Ignore driverId from client, use authenticated one; default timestampMs if omitted
            long effectiveTimestampMs = message.getTimestampMs() != null
                    ? message.getTimestampMs()
                    : System.currentTimeMillis();
            LocationMessage serverMessage = new LocationMessage(
                    driverId, message.getTripId(), message.getLatitude(), message.getLongitude(), effectiveTimestampMs);

            // Use a composite key: driverId_tripId; enforce per-key monotonic timestamp atomically
            String key = driverId + "_" + message.getTripId();
            boolean[] accepted = {false};
            latestTimestamps.compute(key, (k, previousTs) -> {
                if (previousTs != null && effectiveTimestampMs < previousTs) {
                    return previousTs;
                }
                accepted[0] = true;
                latestLocations.put(k, serverMessage);
                appendLocationHistory(k, serverMessage);
                return effectiveTimestampMs;
            });

            if (!accepted[0]) {
                log.debug("Ignored out-of-order GPS update for key={} (incomingTs={})", key, effectiveTimestampMs);
                return null;
            }

            evictExcessKeysIfNeeded(MAX_TRACKED_KEYS);

            // Update database for consistency (don't let DB errors break WebSocket)
            try {
                log.debug("Updating database for driver {}", driverId);
                // Get driver by username first, then update location
                com.logiflow.server.models.Driver driver = driverService.getCurrentDriver(driverId);
                if (driver != null) {
                    Integer driverIntId = driver.getDriverId();
                    log.debug("Found driver - ID: {}, Username: {}", driverIntId, driverId);

                    driverService.updateMyLocation(
                        driverIntId,  // Use integer driver ID
                        BigDecimal.valueOf(message.getLatitude()),
                        BigDecimal.valueOf(message.getLongitude())
                    );
                    log.debug("Database updated successfully for driver: {}", driverId);
                } else {
                    log.warn("Driver lookup returned null for username: {}", driverId);
                }
            } catch (Exception e) {
                // Log error but don't fail the WebSocket response
                log.error("Failed to update driver location in database: {}", e.getMessage());
                // Don't print full stack trace for LazyInitializationException
                if (e.getMessage() != null && !e.getMessage().contains("LazyInitializationException")) {
                    log.error("Stack trace:", e);
                }
            }

            // Also publish to trip-scoped topic so dispatch can subscribe by trip
            messagingTemplate.convertAndSend("/topic/trips/" + message.getTripId() + "/location", serverMessage);

            return serverMessage; // Broadcast to /topic/locations
        } else {
            log.warn("Invalid GPS message - driverId: {}, message: {}", driverId, message);
        }
        return null;
    }
    private static Integer parseNumericTripId(String rawTripId) {
        try {
            int parsed = Integer.parseInt(rawTripId);
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // Get location history for a driver/trip
    public static java.util.List<LocationMessage> getLocationHistory(String driverId, String tripId) {
        String key = driverId + "_" + tripId;
        java.util.List<LocationMessage> history = locationHistory.get(key);
        if (history == null) {
            return java.util.Collections.emptyList();
        }
        synchronized (history) {
            return new java.util.ArrayList<>(history);
        }
    }

    // Optionally, add a method to get the latest location for a driver/trip
    public static LocationMessage getLatestLocation(String driverId, String tripId) {
        String key = driverId + "_" + tripId;
        return latestLocations.get(key);
    }

    // DTO for location messages
    public static class LocationMessage {
        private String driverId;
        private String tripId;
        private double latitude;
        private double longitude;
        private Long timestampMs;

        public LocationMessage() {}
        public LocationMessage(String driverId, String tripId, double latitude, double longitude) {
            this(driverId, tripId, latitude, longitude, null);
        }
        public LocationMessage(String driverId, String tripId, double latitude, double longitude, Long timestampMs) {
            this.driverId = driverId;
            this.tripId = tripId;
            this.latitude = latitude;
            this.longitude = longitude;
            this.timestampMs = timestampMs;
        }

        public String getDriverId() { return driverId; }
        public void setDriverId(String driverId) { this.driverId = driverId; }
        public String getTripId() { return tripId; }
        public void setTripId(String tripId) { this.tripId = tripId; }
        public double getLatitude() { return latitude; }
        public void setLatitude(double latitude) { this.latitude = latitude; }
        public double getLongitude() { return longitude; }
        public void setLongitude(double longitude) { this.longitude = longitude; }
        public Long getTimestampMs() { return timestampMs; }
        public void setTimestampMs(Long timestampMs) { this.timestampMs = timestampMs; }

        @Override
        public String toString() {
            return "LocationMessage{" +
                    "driverId='" + driverId + '\'' +
                    ", tripId='" + tripId + '\'' +
                    ", latitude=" + latitude +
                    ", longitude=" + longitude +
                    ", timestampMs=" + timestampMs +
                    '}';
        }
    }
}
