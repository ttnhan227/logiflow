package com.logiflow.server.websocket;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

import java.util.Arrays;

@Configuration
@EnableWebSocketMessageBroker
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    public static final long[] HEARTBEAT_INTERVALS_MS = new long[]{10000L, 10000L};

    private final JwtHandshakeInterceptor jwtHandshakeInterceptor;
    private final StompAuthChannelInterceptor stompAuthChannelInterceptor;
    private final String[] allowedOriginPatterns;
    private TaskScheduler messageBrokerTaskScheduler;

    public WebSocketConfig(
            JwtHandshakeInterceptor jwtHandshakeInterceptor,
            StompAuthChannelInterceptor stompAuthChannelInterceptor,
            @Value("${app.cors.allowed-origins:}") String allowedOrigins) {
        this.jwtHandshakeInterceptor = jwtHandshakeInterceptor;
        this.stompAuthChannelInterceptor = stompAuthChannelInterceptor;
        this.allowedOriginPatterns = parseAllowedOrigins(allowedOrigins);
    }

    @Autowired
    public void setMessageBrokerTaskScheduler(
            @Lazy @Qualifier("messageBrokerTaskScheduler") TaskScheduler messageBrokerTaskScheduler) {
        this.messageBrokerTaskScheduler = messageBrokerTaskScheduler;
    }

    static String[] parseAllowedOrigins(String rawOrigins) {
        if (rawOrigins == null || rawOrigins.isBlank()) {
            return new String[0];
        }
        return Arrays.stream(rawOrigins.split(","))
                .map(String::trim)
                .filter(origin -> !origin.isEmpty())
                .toArray(String[]::new);
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(stompAuthChannelInterceptor);
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry config) {
        var broker = config.enableSimpleBroker("/topic", "/queue"); // For broadcasting to clients and personal queues
        if (messageBrokerTaskScheduler != null) {
            broker.setTaskScheduler(messageBrokerTaskScheduler)
                    .setHeartbeatValue(HEARTBEAT_INTERVALS_MS);
        }
        config.setApplicationDestinationPrefixes("/app"); // For client-to-server messages
        config.setUserDestinationPrefix("/user"); // For user-specific destinations
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        // Driver tracking endpoint - requires JWT authentication
        registry.addEndpoint("/ws/tracking")
                .setAllowedOriginPatterns(allowedOriginPatterns)
                .addInterceptors(jwtHandshakeInterceptor)
                .withSockJS();

        // Admin notifications endpoint - Enable SockJS for web clients
        registry.addEndpoint("/ws/notifications")
                .setAllowedOriginPatterns(allowedOriginPatterns)
                .addInterceptors(jwtHandshakeInterceptor)
                .withSockJS();

        // Native WebSocket endpoint for mobile clients (non-SockJS)
        registry.addEndpoint("/ws/notifications-native")
                .setAllowedOriginPatterns(allowedOriginPatterns)
                .addInterceptors(jwtHandshakeInterceptor);
    }
}
