package io.github.q7nm.sencentra.peer;

public record Contact(String nodeId, String nickname, String manualHost,
                Integer manualPort, long createdAt) {
}
