package io.github.q7nm.sencentra.security.session;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.protocol.payload.handshake.AuthPayload;
import io.github.q7nm.sencentra.protocol.payload.handshake.E2EAuthPayload;
import io.github.q7nm.sencentra.protocol.payload.handshake.E2EHelloReplyPayload;
import io.github.q7nm.sencentra.protocol.payload.handshake.E2EReadyPayload;
import io.github.q7nm.sencentra.protocol.payload.handshake.HelloPayload;
import io.github.q7nm.sencentra.storage.directory.PeerStorage;

public class EndToEndHandshakeService implements AutoCloseable {

    private final NodeIdentity localIdentity;
    private final HelloService helloService;
    private final AuthService authService;
    private final KeyAgreementService keyAgreementService;
    private final KeyConfirmationService keyConfirmationService;
    private final PeerStorage peerStorage;
    private volatile Runnable peerChangeHandler = () -> {
    };

    private final ConcurrentHashMap<String, E2EHandshakeState> handshakes;
    private final ConcurrentHashMap<String, PendingSession> pendingSessions;
    private final SessionKeyCache sessions = new SessionKeyCache(NetworkLimits.MAX_SESSIONS);
    private boolean closed;
    private final Map<String, Long> handshakeDeadlines = new HashMap<>();

    public EndToEndHandshakeService(NodeIdentity localIdentity, HelloService helloService, AuthService authService,
            KeyAgreementService keyAgreementService, KeyConfirmationService keyConfirmationService,
            PeerStorage peerStorage) {
        if (localIdentity == null || localIdentity.keyPair() == null) {
            throw new IllegalArgumentException("Invalid local identity");
        }

        if (helloService == null || authService == null || keyAgreementService == null
                || keyConfirmationService == null) {
            throw new IllegalArgumentException("Handshake services must not be null");
        }

        this.localIdentity = localIdentity;
        this.helloService = helloService;
        this.authService = authService;
        this.keyAgreementService = keyAgreementService;
        this.keyConfirmationService = keyConfirmationService;
        this.peerStorage = Objects.requireNonNull(peerStorage);

        this.handshakes = new ConcurrentHashMap<>();
        this.pendingSessions = new ConcurrentHashMap<>();
    }

    public void setPeerChangeHandler(Runnable handler) {
        this.peerChangeHandler = Objects.requireNonNull(handler);
    }

    private void rememberPeer(E2EHandshakeState state) throws SQLException {
        var hello = state.remoteHello().payload();
        if (peerStorage.rememberAuthenticatedPeer(hello.nodeId(), hello.publicKey())) {
            peerChangeHandler.run();
        }
    }

    public synchronized E2EHandshakeState beginHandshake(String destinationId) throws GeneralSecurityException {

        requireOpen();
        if (destinationId == null || destinationId.isBlank()) {
            throw new IllegalArgumentException("Destination ID must not be empty");
        }

        if (localIdentity.nodeId().equals(destinationId)) {
            throw new IllegalArgumentException("Cannot handshake with self");
        }

        checkHandshakeCapacity();
        if (hasInitiator(destinationId))
            throw new GeneralSecurityException("Handshake already in progress");
        HelloSession localSession = helloService.createHello(localIdentity);

        E2EHandshakeState state = E2EHandshakeState.createInitiatorState(localIdentity.nodeId(), destinationId,
                localSession);

        if (localIdentity.nodeId().compareTo(destinationId) < 0)
            supersedeResponders(destinationId, "");
        handshakes.put(state.handshakeId(), state);
        rememberDeadline(state.handshakeId());

        return state;
    }

    public synchronized E2EHelloReplyPayload processHello(String handshakeId, String initiatorId,
            HelloPayload remotePayload) throws GeneralSecurityException, IOException {

        requireOpen();
        if (handshakeId == null || handshakeId.isBlank()) {
            throw new IllegalArgumentException("Handshake ID must not be empty");
        }

        if (initiatorId == null || initiatorId.isBlank()) {
            throw new IllegalArgumentException("Initiator ID must not be empty");
        }

        if (remotePayload == null || !initiatorId.equals(remotePayload.nodeId())) {
            throw new GeneralSecurityException("Initiator identity mismatch");
        }

        checkHandshakeCapacity();
        if (handshakeDeadlines.containsKey(handshakeId)) {
            throw new GeneralSecurityException("Duplicate handshake ID");
        }

        VerifiedHello remoteHello = helloService.verifyHello(remotePayload);
        if (localIdentity.nodeId().compareTo(initiatorId) < 0 && hasInitiator(initiatorId))
            throw new SupersededHandshakeException();

        HelloSession localSession = helloService.createHello(localIdentity);

        E2EHandshakeState state = E2EHandshakeState.createResponderState(initiatorId, localIdentity.nodeId(),
                handshakeId, localSession, remoteHello);

        AuthPayload authentication = authService.createAuth(localIdentity, localSession.payload(), remoteHello);

        handshakes.put(handshakeId, state);
        rememberDeadline(handshakeId);

        return new E2EHelloReplyPayload(localSession.payload(), authentication);
    }

    public synchronized E2EAuthPayload processHelloReply(String handshakeId, E2EHelloReplyPayload reply)
            throws GeneralSecurityException, IOException {

        E2EHandshakeState state = requireHandshake(handshakeId);

        if (state.role() != E2EHandshakeState.Role.INITIATOR) {
            throw new GeneralSecurityException("Invalid handshake role");
        }

        if (reply == null) {
            throw new IllegalArgumentException("Reply must not be null");
        }

        if (state.hasRemoteHello()) {
            throw new GeneralSecurityException("Handshake reply already processed");
        }

        VerifiedHello remoteHello = helloService.verifyHello(reply.hello());

        if (!state.responderId().equals(remoteHello.payload().nodeId())) {
            throw new GeneralSecurityException("Responder identity mismatch");
        }

        authService.verifyAuth(reply.authentication(), remoteHello, state.localSession().payload());

        E2EHandshakeState updatedState = state.withRemoteHello(remoteHello);

        AuthPayload authentication = authService.createAuth(localIdentity, updatedState.localSession().payload(),
                remoteHello);

        SessionKeys keys = keyAgreementService.deriveKeys(updatedState.localSession(), remoteHello);

        boolean retained = false;
        try {
            byte[] confirmation = keyConfirmationService.createSendConfirmation(keys, handshakeId,
                    updatedState.initiatorId(), updatedState.responderId(), KeyConfirmationService.Phase.INITIATOR);
            var result = new E2EAuthPayload(authentication, confirmation);
            var pending = new PendingSession(updatedState.responderId(), keys);
            if (!handshakes.replace(handshakeId, state, updatedState)) {
                throw new GeneralSecurityException("Handshake state changed");
            }
            if (pendingSessions.putIfAbsent(handshakeId, pending) != null) {
                handshakes.remove(handshakeId, updatedState);
                throw new GeneralSecurityException("Pending session already exists");
            }
            retained = true;
            return result;
        } finally {
            if (!retained)
                keys.close();
        }
    }

    synchronized AuthResult processAuth(String handshakeId, E2EAuthPayload authPayload)
            throws GeneralSecurityException, IOException, SQLException {

        E2EHandshakeState state = requireHandshake(handshakeId);

        if (state.role() != E2EHandshakeState.Role.RESPONDER) {
            throw new GeneralSecurityException("Invalid handshake role");
        }

        if (!state.hasRemoteHello()) {
            throw new GeneralSecurityException("Remote hello is missing");
        }

        if (authPayload == null) {
            throw new IllegalArgumentException("Auth payload must not be null");
        }

        authService.verifyAuth(authPayload.authentication(), state.remoteHello(), state.localSession().payload());

        SessionKeys keys = keyAgreementService.deriveKeys(state.localSession(), state.remoteHello());

        boolean retained = false;
        try {
            boolean validConfirmation = keyConfirmationService.verifyReceiveConfirmation(keys, handshakeId,
                    state.initiatorId(), state.responderId(), KeyConfirmationService.Phase.INITIATOR,
                    authPayload.keyConfirmation());
            if (!validConfirmation) {
                throw new GeneralSecurityException("Initiator key confirmation failed");
            }
            byte[] confirmation = keyConfirmationService.createSendConfirmation(keys, handshakeId, state.initiatorId(),
                    state.responderId(), KeyConfirmationService.Phase.RESPONDER);
            var result = new E2EReadyPayload(confirmation);
            rememberPeer(state);
            requireOpen();
            if (handshakes.get(handshakeId) != state)
                throw new GeneralSecurityException("Handshake state changed");
            sessions.install(state.initiatorId(), keys);
            retained = true;
            var superseded = localIdentity.nodeId().compareTo(state.initiatorId()) > 0
                    ? supersedeInitiators(state.initiatorId())
                    : List.<String>of();
            supersedeResponders(state.initiatorId(), handshakeId);
            abortHandshake(handshakeId);
            return new AuthResult(result, superseded);
        } finally {
            if (!retained)
                keys.close();
        }
    }

    public synchronized void processReady(String handshakeId, E2EReadyPayload readyPayload)
            throws GeneralSecurityException, SQLException {

        E2EHandshakeState state = requireHandshake(handshakeId);

        if (state.role() != E2EHandshakeState.Role.INITIATOR) {
            throw new GeneralSecurityException("Invalid handshake role");
        }

        if (readyPayload == null) {
            throw new IllegalArgumentException("Ready payload must not be null");
        }

        PendingSession pending = pendingSessions.get(handshakeId);

        if (pending == null) {
            throw new GeneralSecurityException("Pending session does not exist");
        }

        boolean validConfirmation = keyConfirmationService.verifyReceiveConfirmation(pending.keys(), handshakeId,
                state.initiatorId(), state.responderId(), KeyConfirmationService.Phase.RESPONDER,
                readyPayload.keyConfirmation());

        if (!validConfirmation) {
            throw new GeneralSecurityException("Responder key confirmation failed");
        }

        rememberPeer(state);
        requireOpen();
        if (!pendingSessions.remove(handshakeId, pending))
            throw new GeneralSecurityException("Pending session changed");
        sessions.install(pending.remoteNodeId(), pending.keys());
        abortHandshake(handshakeId);
    }

    public synchronized Optional<SessionKeys> findSession(String remoteNodeId) {
        validateRemoteId(remoteNodeId);
        return sessions.find(remoteNodeId);
    }

    public synchronized Optional<ReceiveKeys> findReceiveKeys(String remoteNodeId) {
        validateRemoteId(remoteNodeId);
        long now = System.nanoTime();
        var keys = sessions.receiveKeys(remoteNodeId);
        for (var entry : pendingSessions.entrySet()) {
            PendingSession pending = entry.getValue();
            if (pending.remoteNodeId().equals(remoteNodeId)
                    && now - Objects.requireNonNull(handshakeDeadlines.get(entry.getKey())) < 0)
                keys.add(pending.keys().receiveKey());
        }
        return keys.isEmpty() ? Optional.empty() : Optional.<ReceiveKeys>of(new ReceiveKeys(keys));
    }

    public synchronized boolean hasSession(String remoteNodeId) {
        validateRemoteId(remoteNodeId);
        return sessions.contains(remoteNodeId);
    }

    private static void validateRemoteId(String remoteNodeId) {
        if (remoteNodeId == null || remoteNodeId.isBlank())
            throw new IllegalArgumentException("Remote node ID must not be empty");
    }

    private boolean hasInitiator(String peer) {
        return handshakes.values().stream().anyMatch(
                state -> state.role() == E2EHandshakeState.Role.INITIATOR && state.responderId().equals(peer));
    }

    private List<String> supersedeInitiators(String peer) {
        var ids = handshakes.values().stream()
                .filter(state -> state.role() == E2EHandshakeState.Role.INITIATOR && state.responderId().equals(peer))
                .map(state -> Objects.requireNonNull(state).handshakeId()).toList();
        for (String id : ids) {
            PendingSession pending = pendingSessions.get(id);
            if (pending != null)
                sessions.retainReceiveKey(peer, pending.keys().receiveKey());
            supersedeHandshake(id);
        }
        return ids;
    }

    private void supersedeResponders(String peer, String winner) {
        long deadline = winner.isEmpty() ? 0 : Objects.requireNonNull(handshakeDeadlines.get(winner));
        var ids = handshakes.values().stream()
                .filter(state -> state.role() == E2EHandshakeState.Role.RESPONDER && state.initiatorId().equals(peer)
                        && !state.handshakeId().equals(winner)
                        && (winner.isEmpty()
                                || deadline - Objects.requireNonNull(handshakeDeadlines.get(state.handshakeId())) > 0))
                .map(state -> Objects.requireNonNull(state).handshakeId()).toList();
        ids.forEach(this::supersedeHandshake);
    }

    private void supersedeHandshake(String handshakeId) {
        handshakes.remove(handshakeId);
        PendingSession pending = pendingSessions.remove(handshakeId);
        if (pending != null)
            pending.keys().close();
    }

    public synchronized void abortHandshake(String handshakeId) {
        if (handshakeId == null || handshakeId.isBlank()) {
            return;
        }

        handshakes.remove(handshakeId);
        PendingSession pending = pendingSessions.remove(handshakeId);
        if (pending != null)
            pending.keys().close();
        handshakeDeadlines.remove(handshakeId);
    }

    public synchronized void removeExpiredHandshakes() {
        removeExpiredHandshakes(System.nanoTime());
    }

    synchronized void removeExpiredHandshakes(long now) {
        var expired = handshakeDeadlines.entrySet().stream().filter(entry -> now - entry.getValue() >= 0)
                .map(nonnullValue -> Objects.requireNonNull(nonnullValue).getKey()).toList();
        expired.forEach(this::abortHandshake);
        sessions.expire(now);
    }

    private void checkHandshakeCapacity() throws GeneralSecurityException {
        removeExpiredHandshakes();
        if (handshakeDeadlines.size() >= NetworkLimits.MAX_PENDING_HANDSHAKES) {
            throw new GeneralSecurityException("Too many pending end-to-end handshakes");
        }
    }

    private void rememberDeadline(String handshakeId) {
        handshakeDeadlines.put(handshakeId, System.nanoTime() + TimeUnit.SECONDS.toNanos(20));
    }

    @Override
    public synchronized void close() {
        closed = true;
        pendingSessions.values().forEach(pending -> pending.keys().close());
        pendingSessions.clear();
        handshakes.clear();
        handshakeDeadlines.clear();
        sessions.clear();
    }

    private void requireOpen() {
        if (closed)
            throw new IllegalStateException("Handshake service is closed");
    }

    private E2EHandshakeState requireHandshake(String handshakeId) throws GeneralSecurityException {
        requireOpen();
        if (handshakeId == null || handshakeId.isBlank()) {
            throw new IllegalArgumentException("Handshake ID must not be empty");
        }

        removeExpiredHandshakes();
        E2EHandshakeState state = handshakes.get(handshakeId);

        if (state == null) {
            if (handshakeDeadlines.containsKey(handshakeId))
                throw new SupersededHandshakeException();
            throw new IllegalStateException("Handshake does not exist");
        }

        return state;
    }

    record AuthResult(E2EReadyPayload ready, List<String> superseded) {
    }

    static final class SupersededHandshakeException extends GeneralSecurityException {

        private static final long serialVersionUID = 1L;
    }

    private record PendingSession(String remoteNodeId, SessionKeys keys) {
    }
}
