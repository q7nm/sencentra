package io.github.q7nm.spark.protocol;

public enum PacketType {
    HELLO,
    AUTH,
    PEER_ANNOUNCE,
    PEER_LIST,
    ROUTE_REQUEST,
    ROUTE_REPLY,
    PROBE,
    PROBE_ACK,
    DATA,
    DELIVERY_ACK,
    ROUTE_ERROR,
    PING,
    PONG,
    E2E_HELLO,
    E2E_HELLO_REPLY,
    E2E_AUTH,
    E2E_READY,
    STORAGE_QUERY,
    STORAGE_CAPACITY,
    STORAGE_UPLOAD,
    STORAGE_UPLOAD_RESULT
}
