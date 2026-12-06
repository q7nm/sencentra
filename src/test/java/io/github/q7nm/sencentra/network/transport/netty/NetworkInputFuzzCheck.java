package io.github.q7nm.sencentra.network.transport.netty;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import tools.jackson.databind.ObjectMapper;

import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.relay.RelayUploadService;
import io.github.q7nm.sencentra.protocol.FrameCodec;
import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.payload.files.FileProofPayload;
import io.github.q7nm.sencentra.protocol.payload.messaging.DataPayload;
import io.github.q7nm.sencentra.security.offline.OfflineEncryptionService.Envelope;
import io.github.q7nm.sencentra.storage.relay.RelayStorage;

public final class NetworkInputFuzzCheck {

    private static final long SEED = 0x53454e43454e5452L;
    private static final String SOURCE = "a".repeat(64);
    private static final String DESTINATION = "b".repeat(64);
    private static final ObjectMapper MAPPER = JsonDecoding.createMapper();

    private static void check(boolean value, String message) {
        if (!value)
            throw new AssertionError(message);
    }

    private static void reject(FrameCodec codec, byte[] input) throws IOException {
        try {
            codec.decodePayload(input);
            throw new AssertionError("Malformed packet accepted: " + new String(input, StandardCharsets.UTF_8));
        } catch (IOException expected) {
        }
    }

    private static void checkMalformed(FrameCodec codec, byte[] valid) throws IOException {
        String json = new String(valid, StandardCharsets.UTF_8);
        for (String invalid : List.of("null", "[]", "{}", json + " {}",
                json.replace("\"ttl\":0", "\"ttl\":0.5"),
                json.replace("\"hopIndex\":0", "\"hopIndex\":0.5"),
                json.replace("\"PING\"", "99999"),
                json.replace("\"PING\"", Integer.toString(PacketType.PING.ordinal())),
                json.replace("\"ttl\":0", "\"ttl\":2147483648"),
                json.replace("\"ttl\":0", "\"ttl\":" + "9".repeat(65)),
                json.replace("\"payload\":{}", "\"payload\":" + "[".repeat(40) + "0" + "]".repeat(40)))) {
            check(!json.equals(invalid), "Malformed fixture unchanged");
            reject(codec, invalid.getBytes(StandardCharsets.UTF_8));
        }
        for (int length = 0; length < valid.length; length++)
            reject(codec, Arrays.copyOf(valid, length));
    }

    private static int checkMutations(FrameCodec codec, byte[] valid, Random random) throws IOException {
        int accepted = 0;
        for (int i = 0; i < 1024; i++) {
            byte[] input;
            if (i < 512) {
                input = new byte[random.nextInt(512) + 1];
                random.nextBytes(input);
            } else {
                input = valid.clone();
                for (int j = 0, count = 1 + random.nextInt(8); j < count; j++)
                    input[random.nextInt(input.length)] = (byte) random.nextInt(256);
            }
            Packet decoded;
            try {
                decoded = codec.decodePayload(input);
            } catch (IOException expected) {
                continue;
            }
            accepted++;
            check(codec.decodePayload(codec.encodePayload(decoded)).equals(decoded),
                    "Accepted packet changed on round trip, case " + i);
        }
        return accepted;
    }

    private static void checkFrames(FrameCodec codec, byte[] valid, Random random) {
        byte[] frame = ByteBuffer.allocate(valid.length + FrameCodec.HEADER_SIZE)
                .putInt(valid.length).put(valid).array();
        var admissions = new AtomicInteger();
        var channel = new EmbeddedChannel(new NettyFrameDecoder(codec, size -> {
            check(size == frame.length, "Admission size changed");
            admissions.incrementAndGet();
            return true;
        }, 15_000));
        try {
            for (int i = 0; i < 128; i++) {
                for (int offset = 0; offset < frame.length;) {
                    int count = Math.min(1 + random.nextInt(31), frame.length - offset);
                    boolean emitted = channel.writeInbound(Unpooled.wrappedBuffer(frame, offset, count));
                    offset += count;
                    check(emitted == (offset == frame.length), "Unexpected fragment output");
                }
                byte[] decoded = channel.readInbound();
                check(Arrays.equals(valid, decoded) && channel.readInbound() == null, "Frame boundary changed");
            }
            check(admissions.get() == 128, "Incorrect number of admissions");
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    private static void checkLengths(FrameCodec codec, Random random) throws IOException {
        for (int length : new int[] { 1, NetworkLimits.MAX_FRAME_BYTES })
            codec.admitInboundLength(length, size -> size == length + FrameCodec.HEADER_SIZE);
        for (int i = 0; i < 512; i++) {
            int length = random.nextInt();
            if (length > 0 && length <= NetworkLimits.MAX_FRAME_BYTES) {
                codec.admitInboundLength(length, size -> size == length + FrameCodec.HEADER_SIZE);
            } else {
                try {
                    codec.admitInboundLength(length, size -> {
                        throw new AssertionError("Invalid length reached admission");
                    });
                    throw new AssertionError("Invalid frame length accepted");
                } catch (IOException expected) {
                }
            }
        }
    }

    private static void checkDataPayload(Random random) throws IOException {
        String id = "abcdef01-2345-6789-abcd-ef0123456789";
        for (int i = 0; i < 256; i++) {
            int length = i < 3 ? 63 + i : random.nextInt(129);
            byte[] signature = new byte[length];
            random.nextBytes(signature);
            var node = MAPPER.createObjectNode().put("messageId", id)
                    .put("encryptedPayload", "AQ==").put("signature", signature);
            DataPayload payload;
            try {
                payload = JsonDecoding.tree(MAPPER, node, DataPayload.class);
            } catch (IOException expected) {
                check(length != 64, "Valid signature length rejected");
                continue;
            }
            check(length == 64 && Arrays.equals(payload.signature(), signature), "Invalid signature length accepted");
        }
    }

    private static <T> void rejectTyped(String json, Class<T> type) throws IOException {
        var node = MAPPER.readTree(json);
        try {
            JsonDecoding.tree(MAPPER, node, type);
            throw new AssertionError("Malformed typed payload accepted: " + type.getSimpleName());
        } catch (IOException expected) {
        }
    }

    private static void checkTypedPayloads() throws IOException {
        String id = "abcdef01-2345-6789-abcd-ef0123456789";
        String proof = MAPPER.writeValueAsString(new FileProofPayload(id, 1, 0, new byte[32]));
        check(JsonDecoding.tree(MAPPER, MAPPER.readTree(proof), FileProofPayload.class).index() == 0,
                "Canonical proof rejected");
        rejectTyped(proof.replace("\"index\":0", "\"index\":0.5"), FileProofPayload.class);
        rejectTyped(proof.replace("\"fileBytes\":1", "\"fileBytes\":1.5"), FileProofPayload.class);
        var command = new RelayUploadService.Command(RelayUploadService.Operation.RESERVE, id, DESTINATION,
                RelayStorage.Kind.FILE, 1, 1000, 0, new byte[0], 1234, new byte[64]);
        String upload = MAPPER.writeValueAsString(command);
        check(JsonDecoding.tree(MAPPER, MAPPER.readTree(upload), RelayUploadService.Command.class)
                .operation() == RelayUploadService.Operation.RESERVE, "Canonical upload command rejected");
        rejectTyped(upload.replace("\"operation\":\"RESERVE\"", "\"operation\":0"), RelayUploadService.Command.class);
        rejectTyped(upload.replace("\"kind\":\"FILE\"", "\"kind\":" + RelayStorage.Kind.FILE.ordinal()),
                RelayUploadService.Command.class);
        rejectTyped(upload.replace("\"retentionMillis\":1000", "\"retentionMillis\":1000.5"),
                RelayUploadService.Command.class);
        var envelope = new Envelope(id, SOURCE, DESTINATION, 1000, new byte[1], new byte[32], new byte[32],
                new byte[17], new byte[64]);
        String json = MAPPER.writeValueAsString(envelope);
        check(JsonDecoding.read(MAPPER, json.getBytes(StandardCharsets.UTF_8), Envelope.class).createdAt() == 1000,
                "Canonical offline envelope rejected");
        for (String invalid : List.of(json.replace("\"createdAt\":1000", "\"createdAt\":1000.5"),
                json.replace("\"createdAt\":1000", "\"createdAt\":1000,\"createdAt\":1000"), json + " {}")) {
            check(!json.equals(invalid), "Malformed envelope fixture unchanged");
            try {
                JsonDecoding.read(MAPPER, invalid.getBytes(StandardCharsets.UTF_8), Envelope.class);
                throw new AssertionError("Malformed offline envelope accepted");
            } catch (IOException expected) {
            }
        }
    }

    public static void main(String[] args) throws Exception {
        var random = new Random(SEED);
        var statistics = new NetworkStatistics();
        var codec = new FrameCodec(statistics);
        var packet = new Packet(PacketType.PING, SOURCE, DESTINATION, "fuzz", 0, List.of(), 0,
                MAPPER.createObjectNode());
        byte[] valid = codec.encodePayload(packet);
        checkMalformed(codec, valid);
        int accepted = checkMutations(codec, valid, random);
        checkFrames(codec, valid, random);
        checkLengths(codec, random);
        checkDataPayload(random);
        checkTypedPayloads();
        check(codec.decodePayload(valid).equals(packet), "Valid packet rejected after malformed inputs");
        System.out.println("Network input fuzz checks passed: seed=" + SEED + ", mutations=1024, accepted=" + accepted
                + ", fragmented frames=128, lengths=512, payloads=256");
    }
}
