import { Client } from '@stomp/stompjs';
import SockJS from 'sockjs-client';
import authService from './auth/authService';
import { backendBaseUrl } from '../config/env';
import { getStompAuthToken, getStompConnectHeaders } from './stompAuth';

class NotificationClient {
  constructor() {
    this.client = null;
    this.subscriptions = [];
    this.listeners = [];
    this.isConnected = false;
    this.connectPromise = null;
  }

  connect() {
    if (this.isConnected) {
      return Promise.resolve();
    }

    if (!getStompAuthToken()) {
      return Promise.reject(new Error('No authentication token available for notification WebSocket'));
    }

    if (this.connectPromise) {
      return this.connectPromise;
    }

    this.connectPromise = new Promise((resolve, reject) => {
      const socketUrl = `${backendBaseUrl}/ws/notifications`;
      let settled = false;
      let timeoutId = null;

      const clearConnectTimer = () => {
        if (timeoutId !== null) {
          clearTimeout(timeoutId);
          timeoutId = null;
        }
      };

      // Determine topic based on user role
      const user = authService.getCurrentUser();
      const topic = user?.role === 'DISPATCHER' ? '/topic/dispatcher/notifications' : '/topic/admin/notifications';

      const client = new Client({
        webSocketFactory: () => new SockJS(socketUrl),
        connectHeaders: getStompConnectHeaders(),
        beforeConnect: () => {
          if (this.client) {
            this.client.connectHeaders = getStompConnectHeaders();
          }
        },
        reconnectDelay: 5000,
        heartbeatIncoming: 4000,
        heartbeatOutgoing: 4000,

        onConnect: () => {
          clearConnectTimer();
          this.isConnected = true;

          // Clear any existing subscriptions before re-subscribing
          try {
            this.subscriptions.forEach(sub => {
              try {
                sub.unsubscribe();
              } catch {
                // A stale subscription may already be closed.
              }
            });
          } finally {
            this.subscriptions = [];
          }

          // Subscribe to role-specific notifications topic
          if (!this.client || !this.client.connected) {
            console.error('STOMP client not connected when attempting to subscribe');
            this.isConnected = false;
            this.connectPromise = null;
            if (!settled) {
              settled = true;
              reject(new Error('STOMP client not connected'));
            }
            return;
          }

          const subscription = this.client.subscribe(topic, (message) => {
            try {
              const notification = JSON.parse(message.body);
              this.notifyListeners(notification);
            } catch (e) {
              console.error('Error parsing notification:', e);
            }
          });

          this.subscriptions.push(subscription);
          this.connectPromise = null;
          if (!settled) {
            settled = true;
            resolve();
          }
        },

        onStompError: (frame) => {
          clearConnectTimer();
          console.error('STOMP error:', frame);
          this.isConnected = false;
          this.subscriptions = [];
          this.connectPromise = null;
          if (!settled) {
            settled = true;
            reject(frame);
          }
        },

        onDisconnect: () => {
          this.isConnected = false;
          this.subscriptions = [];
          this.connectPromise = null;
        },

        onWebSocketClose: () => {
          this.isConnected = false;
          this.subscriptions = [];
        },

        onWebSocketError: (error) => {
          clearConnectTimer();
          console.error('WebSocket error:', error);
          this.isConnected = false;
          this.subscriptions = [];
          this.connectPromise = null;
          if (!settled) {
            settled = true;
            reject(error);
          }
        }
      });

      this.client = client;
      client.activate();

      // Timeout after 5 seconds if connection not established
      timeoutId = setTimeout(() => {
        if (!this.isConnected && !settled) {
          settled = true;
          console.error('Connection timeout');
          this.connectPromise = null;
          client.deactivate();
          reject(new Error('WebSocket connection timeout'));
        }
      }, 5000);
    });

    return this.connectPromise;
  }

  disconnect() {
    if (this.client) {
      this.subscriptions.forEach(sub => sub.unsubscribe());
      this.subscriptions = [];
      this.client.deactivate();
      this.isConnected = false;
      this.connectPromise = null;
    }
  }

  addListener(callback) {
    this.listeners.push(callback);
  }

  removeListener(callback) {
    this.listeners = this.listeners.filter(cb => cb !== callback);
  }

  notifyListeners(notification) {
    this.listeners.forEach(callback => {
      try {
        callback(notification);
      } catch (error) {
        console.error('Error in notification listener:', error);
      }
    });
  }

  /**
   * Allow other parts of the app to push a notification
   * (e.g., chat popup raising a bell badge for driver messages)
   */
  push(notification) {
    // Ensure required fields exist
    const enriched = {
      id: notification.id || `${Date.now()}-${Math.random().toString(36).slice(2)}`,
      type: notification.type || 'TRIP_CHAT',
      severity: notification.severity || 'INFO',
      title: notification.title || 'New chat message',
      message: notification.message || '',
      actionUrl: notification.actionUrl || null,
      actionLabel: notification.actionLabel || null,
      timestamp: notification.timestamp || new Date().toISOString(),
      isRead: false,
      metadata: notification.metadata || null,
    };
    this.notifyListeners(enriched);
  }
}

export default new NotificationClient();
