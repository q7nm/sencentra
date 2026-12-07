package io.github.q7nm.sencentra.security.session;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import tools.jackson.databind.ObjectMapper;

import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.payload.handshake.E2EAuthPayload;
import io.github.q7nm.sencentra.protocol.payload.handshake.E2EHelloReplyPayload;
import io.github.q7nm.sencentra.protocol.payload.handshake.E2EReadyPayload;
import io.github.q7nm.sencentra.protocol.payload.handshake.HelloPayload;
import io.github.q7nm.sencentra.routing.DataRoutingService;
import io.github.q7nm.sencentra.security.session.EndToEndHandshakeService.SupersededHandshakeException;

public class E2ESessionCoordinator {

    private static final long HANDSHAKE_TIMEOUT_SECONDS = 10;

    private final NodeIdentity identity;
    private final EndToEndHandshakeService handshakeService;
    private final DataRoutingService dataRoutingService;
    private final ObjectMapper objectMapper;

    private final ConcurrentMap<String, CompletableFuture<Void>> pending = new ConcurrentHashMap<>();

    private volatile Consumer<Packet> dataHandler = _ -> {
        throw new IllegalStateException("Data handler is not set");
    };

    public E2ESessionCoordinator(NodeIdentity identity, EndToEndHandshakeService handshakeService,
            DataRoutingService dataRoutingService, ObjectMapper objectMapper) {
        if (identity == null || handshakeService == null || dataRoutingService == null || objectMapper == null) {
            throw new IllegalArgumentException("Dependencies must not be null");
        }

        this.identity = identity;
        this.handshakeService = handshakeService;
        this.dataRoutingService = dataRoutingService;
        this.objectMapper = objectMapper;
    }

    public void setDataHandler(Consumer<Packet> handler) {
        if (handler == null) {
            throw new IllegalArgumentException("Data handler must not be null");
        }

        this.dataHandler = handler;
    }

    public Optional<SessionKeys> findSession(String remoteNodeId) {
        return handshakeService.findSession(remoteNodeId);
    }

    public Optional<ReceiveKeys> findReceiveKeys(String remoteNodeId) {
        return handshakeService.findReceiveKeys(remoteNodeId);
    }

    public boolean hasSession(String remoteNodeId) {
        return handshakeService.hasSession(remoteNodeId);
    }

    public CompletableFuture<Void> establishSession(String destinationId) throws Exception {

        E2EHandshakeState state;
        CompletableFuture<Void> future = new CompletableFuture<>();
        synchronized (pending) {
            state = handshakeService.beginHandshake(destinationId);
            pending.put(state.handshakeId(), future);
        }
        String handshakeId = state.handshakeId();
        future.orTimeout(HANDSHAKE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        future.whenComplete((_, error) -> {
            pending.remove(handshakeId, future);
            if (error != null)
                handshakeService.abortHandshake(handshakeId);
        });

        Packet hello = new Packet(PacketType.E2E_HELLO, identity.nodeId(), destinationId, handshakeId, 0, List.of(), 0,
                objectMapper.valueToTree(state.localSession().payload()));

        if (future.isDone())
            return future;
        try {
            dataRoutingService.sendRoutedPacket(hello);
        } catch (IOException | RuntimeException e) {
            if (future.completeExceptionally(e))
                throw e;
        }

        return future;
    }

    public void handleDelivered(Packet packet) {
        try {
            switch (packet.type()) {
                case E2E_HELLO -> onHello(packet);
                case E2E_HELLO_REPLY -> onHelloReply(packet);
                case E2E_AUTH -> onAuth(packet);
                case E2E_READY -> onReady(packet);
                case DATA, DELIVERY_ACK, SESSION_MISSING, TYPING, PROFILE_QUERY, PROFILE_RESULT, FILE_CHUNK,
                        FILE_FINISH, FILE_ACK, FILE_REJECT ->
                    dataHandler.accept(packet);
                default -> throw new IllegalArgumentException("Unsupported delivered packet: " + packet.type());
            }
        } catch (SupersededHandshakeException _) {
        } catch (Exception e) {
            throw new IllegalStateException("End-to-end processing failed", e);
        }
    }

    private void onHello(Packet packet) throws Exception {
        HelloPayload hello = JsonDecoding.tree(objectMapper, packet.payload(), HelloPayload.class);

        E2EHelloReplyPayload reply = handshakeService.processHello(packet.requestId(), packet.sourceId(), hello);

        try {
            respond(packet, PacketType.E2E_HELLO_REPLY, reply);
        } catch (Exception exception) {
            handshakeService.abortHandshake(packet.requestId());
            throw exception;
        }
    }

    private void onHelloReply(Packet packet) throws Exception {
        String handshakeId = packet.requestId();

        try {
            E2EHelloReplyPayload reply = JsonDecoding.tree(objectMapper, packet.payload(), E2EHelloReplyPayload.class);

            E2EAuthPayload auth = handshakeService.processHelloReply(handshakeId, reply);

            respond(packet, PacketType.E2E_AUTH, auth);

        } catch (SupersededHandshakeException _) {
        } catch (Exception e) {
            failPending(handshakeId, e);
            throw e;
        }
    }

    private void onAuth(Packet packet) throws Exception {
        String handshakeId = packet.requestId();

        try {
            E2EAuthPayload auth = JsonDecoding.tree(objectMapper, packet.payload(), E2EAuthPayload.class);

            EndToEndHandshakeService.AuthResult result;
            List<CompletableFuture<Void>> joined = new ArrayList<>();
            synchronized (pending) {
                result = handshakeService.processAuth(handshakeId, auth);
                for (String id : result.superseded()) {
                    var future = pending.remove(id);
                    if (future != null)
                        joined.add(future);
                }
            }
            try {
                respond(packet, PacketType.E2E_READY, result.ready());
                joined.forEach(future -> future.complete(null));
            } catch (Exception exception) {
                joined.forEach(future -> future.completeExceptionally(exception));
                throw exception;
            }

        } catch (SupersededHandshakeException _) {
        } catch (Exception e) {
            handshakeService.abortHandshake(handshakeId);
            throw e;
        }
    }

    private void onReady(Packet packet) throws Exception {
        String handshakeId = packet.requestId();

        try {
            E2EReadyPayload ready = JsonDecoding.tree(objectMapper, packet.payload(), E2EReadyPayload.class);

            handshakeService.processReady(handshakeId, ready);

            CompletableFuture<Void> future = pending.remove(handshakeId);

            if (future != null) {
                future.complete(null);
            }

        } catch (SupersededHandshakeException _) {
        } catch (Exception e) {
            failPending(handshakeId, e);
            throw e;
        }
    }

    private void failPending(String handshakeId, Exception error) {
        CompletableFuture<Void> future = pending.remove(handshakeId);

        if (future != null) {
            future.completeExceptionally(error);
        }
    }

    private void respond(Packet request, PacketType type, Object payload) throws IOException {

        List<String> reversedPath = new ArrayList<>(request.path().reversed());

        Packet response = new Packet(type, identity.nodeId(), request.sourceId(), request.requestId(), 0, List.of(), 0,
                objectMapper.valueToTree(payload));

        dataRoutingService.sendAlongPath(response, reversedPath);
    }
}
