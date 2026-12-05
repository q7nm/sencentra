package io.github.q7nm.sencentra.config;

public final class NetworkLimits {

    public static final int DEFAULT_PORT = 57725;
    public static final int MAX_CONNECTIONS = 64;
    public static final int MAX_CONNECTIONS_PER_IP = 16;
    public static final int MAX_FRAME_BYTES = 1024 * 1024;
    public static final int FRAME_DEADLINE_MILLIS = 15_000;
    public static final int WRITE_DEADLINE_MILLIS = 15_000;
    public static final int MAX_HOPS = 32;
    public static final int MAX_REQUEST_ID_LENGTH = 64;
    public static final int MAX_PENDING_DISCOVERIES = 128;
    public static final int MAX_PENDING_PROBES = 128;
    public static final int MAX_SEEN_REQUESTS = 8192;
    public static final int MAX_ROUTES = 8192;
    public static final int MAX_ROUTES_PER_DESTINATION = 4;
    public static final int MAX_DISCOVERY_PATHS_PER_REQUEST = 8;
    public static final int MAX_GOSSIP_PEERS = 4096;
    public static final int MAX_PENDING_HANDSHAKES = 128;
    public static final int MAX_SESSIONS = 1024;
    public static final int HANDSHAKE_TIMEOUT_MILLIS = 10_000;
    public static final int MAX_ADDRESSES_PER_PEER = 8;
    public static final int MAX_QUEUED_MESSAGES = 1000;
    public static final long MAX_QUEUED_BYTES = 64L * 1024 * 1024;

    public static final int FRAME_BURST = 256;
    public static final int FRAMES_PER_SECOND = 128;
    public static final long INPUT_BYTE_BURST = 8L * 1024 * 1024;
    public static final long INPUT_BYTES_PER_SECOND = 4L * 1024 * 1024;
    public static final long AUTH_INPUT_BYTE_BURST = 16L * 1024 * 1024;
    public static final long AUTH_INPUT_BYTES_PER_SECOND = 24L * 1024 * 1024;
    public static final long MIN_FILE_RELAY_BYTES_PER_SECOND = 1024L * 1024;
    public static final long MAX_FILE_RELAY_BYTES_PER_SECOND = 16L * 1024 * 1024;
    public static final long DEFAULT_FILE_RELAY_BYTES_PER_SECOND = 4L * 1024 * 1024;
    public static final long DEFAULT_RELAY_SEND_BYTES_PER_SECOND = 7L * 1024 * 1024 / 2;

    public static final long DIRECT_FILE_BYTE_BURST = 4L * 1024 * 1024;
    public static final long DIRECT_FILE_BYTES_PER_SECOND = 16L * 1024 * 1024;
    public static final int DIRECT_FILE_FRAME_BURST = 16;
    public static final int DIRECT_FILE_FRAMES_PER_SECOND = 64;
    public static final int INBOUND_CONNECT_BURST = 16;
    public static final int INBOUND_CONNECTS_PER_SECOND = 2;
    public static final int GLOBAL_CONNECT_BURST = 64;
    public static final int GLOBAL_CONNECTS_PER_SECOND = 16;
    public static final int MAX_RATE_LIMIT_ADDRESSES = 4096;
    public static final int ROUTE_PACKET_BURST = 64;
    public static final int ROUTE_PACKETS_PER_SECOND = 16;
    public static final int HANDSHAKE_PACKET_BURST = 32;
    public static final int HANDSHAKE_PACKETS_PER_SECOND = 8;
    public static final int ANNOUNCEMENT_BURST = 96;
    public static final int ANNOUNCEMENTS_PER_SECOND = 24;
    public static final long RATE_LIMIT_IDLE_MILLIS = 120_000;
    public static final long GOSSIP_INTERVAL_MILLIS = 5000;

    public static long validateFileRelayRate(long bytesPerSecond) {
        if (bytesPerSecond < MIN_FILE_RELAY_BYTES_PER_SECOND
                || bytesPerSecond > MAX_FILE_RELAY_BYTES_PER_SECOND)
            throw new IllegalArgumentException("Invalid file relay rate");
        return bytesPerSecond;
    }

    private NetworkLimits() {
    }
}
