package io.github.q7nm.sencentra.files.transit;

import io.github.q7nm.sencentra.protocol.JsonDecoding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

public final class FileRouteRefusal {

    private FileRouteRefusal() {
    }

    public enum Reason {
        POLICY, CAPACITY, RATE
    }

    public record Attempt(String requestId, PacketType type, String transferId, long fileBytes,
            int index, List<String> path) {
        public Attempt {
            if (!uuid(requestId) || !uuid(transferId)
                    || (type != PacketType.FILE_CHUNK && type != PacketType.FILE_FINISH)
                    || fileBytes < 0 || fileBytes > FileManifest.MAX_FILE_BYTES
                    || (type == PacketType.FILE_FINISH ? index != -1
                            : index < 0 || (long) index * FileManifest.CHUNK_BYTES >= fileBytes)
                    || path == null || path.size() < 2 || path.size() > 33
                    || path.stream().anyMatch(id -> id == null || !id.matches("[0-9a-f]{64}"))
                    || path.stream().distinct().count() != path.size()) {
                throw new IllegalArgumentException("Invalid file attempt");
            }
            path = List.copyOf(path);
        }

        public static Attempt from(Packet packet, List<String> path) {
            JsonNode payload = packet.payload();
            if (payload == null || !payload.path("transferId").isTextual()
                    || !payload.path("fileBytes").isIntegralNumber() || !payload.path("fileBytes").canConvertToLong()
                    || !payload.path("index").isIntegralNumber() || !payload.path("index").canConvertToInt()
                    || path.isEmpty() || !packet.sourceId().equals(path.getFirst())
                    || !packet.destinationId().equals(path.getLast())) {
                throw new IllegalArgumentException("Invalid attempt context");
            }
            return new Attempt(packet.requestId(), packet.type(), payload.path("transferId").textValue(),
                    payload.path("fileBytes").longValue(), payload.path("index").intValue(), path);
        }
    }

    public record Payload(PacketType originalType, String transferId, long fileBytes, int index,
            List<String> originalPath, Reason reason, byte[] publicKey, byte[] signature) {
        public Payload {
            originalPath = List.copyOf(originalPath);
            if (reason == null || publicKey == null || publicKey.length != 44
                    || signature == null || signature.length != 64) {
                throw new IllegalArgumentException("Invalid refusal proof");
            }
            publicKey = publicKey.clone();
            signature = signature.clone();
        }

        @Override
        public byte[] publicKey() {
            return publicKey.clone();
        }

        @Override
        public byte[] signature() {
            return signature.clone();
        }
    }

    public static Packet create(NodeIdentity identity, Attempt attempt, Reason reason, ObjectMapper mapper)
            throws Exception {
        List<String> reverse = reversePrefix(attempt.path(), identity.nodeId());
        byte[] key = identity.keyPair().getPublic().getEncoded();
        if (!nodeId(key).equals(identity.nodeId()))
            throw new SecurityException("Invalid relay identity");
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(identity.keyPair().getPrivate());
        signer.update(canonical(attempt, identity.nodeId(), reason));
        Payload payload = new Payload(attempt.type(), attempt.transferId(), attempt.fileBytes(), attempt.index(),
                attempt.path(), reason, key, signer.sign());
        return new Packet(PacketType.FILE_REJECT, identity.nodeId(), attempt.path().getFirst(),
                attempt.requestId(), reverse.size() - 1, reverse, 1, mapper.valueToTree(payload));
    }

    public static Payload read(Packet packet, ObjectMapper mapper) throws Exception {
        JsonNode node = packet.payload();
        if (packet.type() != PacketType.FILE_REJECT || node == null || !node.isObject() || node.size() != 8
                || !node.path("originalType").isTextual() || node.path("originalType").textValue().length() > 16
                || !node.path("reason").isTextual() || node.path("reason").textValue().length() > 16
                || !node.path("transferId").isTextual() || !uuid(node.path("transferId").textValue())
                || !node.path("fileBytes").isIntegralNumber() || !node.path("fileBytes").canConvertToLong()
                || !node.path("index").isIntegralNumber() || !node.path("index").canConvertToInt()
                || !node.path("originalPath").isArray() || node.path("originalPath").size() > 33
                || !boundedBytes(node.path("publicKey"), 44) || !boundedBytes(node.path("signature"), 64)) {
            throw new IllegalArgumentException("Invalid refusal payload");
        }
        for (JsonNode id : node.path("originalPath")) {
            if (!id.isTextual() || !id.textValue().matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("Invalid refusal path");
        }
        Payload payload = JsonDecoding.tree(mapper, node, Payload.class);
        Attempt attempt = attempt(packet, payload);
        if (!packet.destinationId().equals(attempt.path().getFirst())
                || !packet.path().equals(reversePrefix(attempt.path(), packet.sourceId()))) {
            throw new SecurityException("Invalid refusal return path");
        }
        return payload;
    }

    public static Attempt attempt(Packet packet, Payload payload) {
        return new Attempt(packet.requestId(), payload.originalType(), payload.transferId(),
                payload.fileBytes(), payload.index(), payload.originalPath());
    }

    public static boolean verifies(Packet packet, Payload payload, Attempt expected) throws Exception {
        if (!expected.equals(attempt(packet, payload))
                || !packet.destinationId().equals(expected.path().getFirst())
                || !packet.path().equals(reversePrefix(expected.path(), packet.sourceId()))
                || !nodeId(payload.publicKey()).equals(packet.sourceId()))
            return false;
        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(
                KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(payload.publicKey())));
        verifier.update(canonical(expected, packet.sourceId(), payload.reason()));
        return verifier.verify(payload.signature());
    }

    public static List<String> reversePrefix(List<String> path, String relayId) {
        int position = path.indexOf(relayId);
        if (position <= 0 || position >= path.size() - 1) {
            throw new IllegalArgumentException("Refusal source is not an intermediate relay");
        }
        var reverse = new ArrayList<>(path.subList(0, position + 1));
        Collections.reverse(reverse);
        return List.copyOf(reverse);
    }

    private static byte[] canonical(Attempt attempt, String relay, Reason reason) throws Exception {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeUTF("SENCENTRA-FILE-REJECT-V1");
            out.writeUTF(attempt.requestId());
            out.writeUTF(attempt.type().name());
            out.writeUTF(attempt.transferId());
            out.writeLong(attempt.fileBytes());
            out.writeInt(attempt.index());
            out.writeInt(attempt.path().size());
            for (String id : attempt.path())
                out.writeUTF(id);
            out.writeUTF(relay);
            out.writeUTF(reason.name());
        }
        return buffer.toByteArray();
    }

    private static boolean uuid(String value) {
        try {
            return value != null && value.length() == 36 && UUID.fromString(value).toString().equals(value);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static boolean boundedBytes(JsonNode node, int size) throws Exception {
        if (node.isBinary())
            return node.binaryValue().length == size;
        return node.isTextual() && node.textValue().length() == 4 * ((size + 2) / 3)
                && node.binaryValue().length == size;
    }

    private static String nodeId(byte[] key) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key));
    }
}
