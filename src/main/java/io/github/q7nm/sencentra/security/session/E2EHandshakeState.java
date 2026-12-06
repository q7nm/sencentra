package io.github.q7nm.sencentra.security.session;

import java.util.UUID;

public record E2EHandshakeState(
        String handshakeId,
        String initiatorId,
        String responderId,
        HelloSession localSession,
        VerifiedHello remoteHello,
        Role role) {

    public enum Role {

        INITIATOR,
        RESPONDER
    }

    public E2EHandshakeState {
        if (handshakeId == null || handshakeId.isBlank()) {
            throw new IllegalArgumentException("Handshake ID must not be empty");
        }

        if (initiatorId == null || initiatorId.isBlank()) {
            throw new IllegalArgumentException("Initiator ID must not be empty");
        }

        if (responderId == null || responderId.isBlank()) {
            throw new IllegalArgumentException("Responder ID must not be empty");
        }

        if (initiatorId.equals(responderId)) {
            throw new IllegalArgumentException("Handshake participants must differ");
        }

        if (localSession == null) {
            throw new IllegalArgumentException("Local session must not be null");
        }

        if (role == null) {
            throw new IllegalArgumentException("Role must not be null");
        }

        String expectedLocalId = role == Role.INITIATOR
                ? initiatorId
                : responderId;

        if (!expectedLocalId.equals(localSession.payload().nodeId())) {
            throw new IllegalArgumentException("Local session identity mismatch");
        }

        if (remoteHello != null) {
            String expectedRemoteId = role == Role.INITIATOR
                    ? responderId
                    : initiatorId;

            if (!expectedRemoteId.equals(remoteHello.payload().nodeId())) {
                throw new IllegalArgumentException("Remote identity mismatch");
            }
        }
    }

    public static E2EHandshakeState createInitiatorState(
            String localNodeId,
            String destinationId,
            HelloSession localSession) {
        return new E2EHandshakeState(
                UUID.randomUUID().toString(),
                localNodeId,
                destinationId,
                localSession,
                null,
                Role.INITIATOR);
    }

    public static E2EHandshakeState createResponderState(
            String initiatorId,
            String localNodeId,
            String handshakeId,
            HelloSession localSession,
            VerifiedHello remoteHello) {
        return new E2EHandshakeState(
                handshakeId,
                initiatorId,
                localNodeId,
                localSession,
                remoteHello,
                Role.RESPONDER);
    }

    public E2EHandshakeState withRemoteHello(VerifiedHello hello) {
        return new E2EHandshakeState(
                handshakeId,
                initiatorId,
                responderId,
                localSession,
                hello,
                role);
    }

    public boolean hasRemoteHello() {
        return remoteHello != null;
    }
}
