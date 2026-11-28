package io.github.q7nm.spark.config;

public final class NetworkLimits {

    public static final int MAX_CONNECTIONS = 64;
    public static final int MAX_CONNECTIONS_PER_IP = 16;
    public static final int MAX_FRAME_BYTES = 1024 * 1024;
    public static final int MAX_HOPS = 32;
    public static final int MAX_REQUEST_ID_LENGTH = 64;
    public static final int MAX_PENDING_DISCOVERIES = 128;
    public static final int MAX_PENDING_PROBES = 128;
    public static final int MAX_SEEN_REQUESTS = 8192;
    public static final int MAX_ROUTES = 8192;
    public static final int MAX_GOSSIP_PEERS = 4096;
    public static final int MAX_PENDING_HANDSHAKES = 128;
    public static final int MAX_SESSIONS = 1024;
    public static final int HANDSHAKE_TIMEOUT_MILLIS = 10_000;
    public static final int MAX_ADDRESSES_PER_PEER = 8;
    public static final int MAX_QUEUED_MESSAGES = 1000;
    public static final long MAX_QUEUED_BYTES = 64L * 1024 * 1024;

    private NetworkLimits() {
    }
}
