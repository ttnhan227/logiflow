import { Client } from '@stomp/stompjs';
import SockJS from 'sockjs-client';
import { backendBaseUrl } from '../config/env';
import { getStompAuthToken, getStompConnectHeaders } from './stompAuth';

class ChatClient {
  constructor() {
    this.client = null;
    this.isConnected = false;
    this.subscriptions = new Map();
    this.subscriptionHandlers = new Map();
    this.connectPromise = null;
  }

  connect() {
    if (this.isConnected) return Promise.resolve();
    if (!getStompAuthToken()) {
      return Promise.reject(new Error('No authentication token available for chat WebSocket'));
    }
    if (this.connectPromise) {
      return this.connectPromise;
    }

    this.connectPromise = new Promise((resolve, reject) => {
      // reuse notifications endpoint for chat messages as well (same broker)
      const socketUrl = `${backendBaseUrl}/ws/notifications`;
      let settled = false;
      let timeoutId = null;

      const clearConnectTimer = () => {
        if (timeoutId !== null) {
          clearTimeout(timeoutId);
          timeoutId = null;
        }
      };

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
          this.connectPromise = null;
          this.resubscribeAll();
          if (!settled) {
            settled = true;
            resolve();
          }
        },
        onStompError: (frame) => {
          clearConnectTimer();
          this.isConnected = false;
          this.subscriptions.clear();
          this.connectPromise = null;
          if (!settled) {
            settled = true;
            reject(frame);
          }
        },
        onWebSocketError: (err) => {
          clearConnectTimer();
          this.isConnected = false;
          this.subscriptions.clear();
          this.connectPromise = null;
          if (!settled) {
            settled = true;
            reject(err);
          }
        },
        onWebSocketClose: () => {
          this.isConnected = false;
          this.subscriptions.clear();
        },
        onDisconnect: () => {
          this.isConnected = false;
          this.subscriptions.clear();
          this.connectPromise = null;
        },
      });

      this.client = client;
      client.activate();

      timeoutId = setTimeout(() => {
        if (!this.isConnected && !settled) {
          settled = true;
          this.connectPromise = null;
          client.deactivate();
          reject(new Error('WebSocket connection timeout'));
        }
      }, 5000);
    });

    return this.connectPromise;
  }

  resubscribeAll() {
    if (!this.client || !this.client.connected) return;
    for (const sub of this.subscriptions.values()) {
      try {
        sub.unsubscribe();
      } catch {
        // Stale subscription may already be closed.
      }
    }
    this.subscriptions.clear();

    for (const [topic, onMessage] of this.subscriptionHandlers.entries()) {
      const sub = this.client.subscribe(topic, (msg) => {
        try {
          const data = JSON.parse(msg.body);
          onMessage(data);
        } catch {
          onMessage(null);
        }
      });
      this.subscriptions.set(topic, sub);
    }
  }

  disconnect() {
    this.subscriptionHandlers.clear();
    if (this.client) {
      for (const sub of this.subscriptions.values()) {
        try {
          sub.unsubscribe();
        } catch {
          // Ignore already-closed subscriptions.
        }
      }
      this.subscriptions.clear();
      this.client.deactivate();
      this.isConnected = false;
      this.connectPromise = null;
    }
  }

  subscribeToDriverChat(driverUsername, onMessage) {
    if (!this.client || !this.isConnected) throw new Error('ChatClient not connected');

    // We piggyback on driver notification topic; CHAT messages have type=CHAT
    const topic = `/topic/driver/${driverUsername}`;
    this.subscriptionHandlers.set(topic, onMessage);
    if (this.subscriptions.has(topic)) return;

    const sub = this.client.subscribe(topic, (msg) => {
      try {
        const data = JSON.parse(msg.body);
        onMessage(data);
      } catch {
        onMessage(null);
      }
    });

    this.subscriptions.set(topic, sub);
  }

  unsubscribeToDriverChat(driverUsername) {
    const topic = `/topic/driver/${driverUsername}`;
    this.subscriptionHandlers.delete(topic);
    const sub = this.subscriptions.get(topic);
    if (sub) {
      try {
        sub.unsubscribe();
      } catch {
        // Ignore already-closed subscriptions.
      }
    }
    this.subscriptions.delete(topic);
  }
}

export default new ChatClient();
