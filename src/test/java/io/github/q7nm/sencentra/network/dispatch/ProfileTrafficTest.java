package io.github.q7nm.sencentra.network.dispatch;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.github.q7nm.sencentra.app.profile.ProfileDetails;
import io.github.q7nm.sencentra.app.profile.ProfileWire;
import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.config.ProfileLimits;
import io.github.q7nm.sencentra.files.image.ImageCompression;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.metrics.TokenBucket;
import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.codec.FrameCodec;
import io.github.q7nm.sencentra.protocol.payload.ProfilePayload;
import io.github.q7nm.sencentra.protocol.payload.peer.PeerAnnouncePayload;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Tag("unit")
@Tag("profile-network")
@Timeout(180)
final class ProfileTrafficTest {

    private static final ObjectMapper MAPPER = JsonDecoding.createMapper();
    private static final FrameCodec CODEC = new FrameCodec(new NetworkStatistics());
    private static final String SOURCE = "a".repeat(64), DESTINATION = "b".repeat(64);
    private static final String ID = "abcdef01-2345-6789-abcd-ef0123456789";

    private static JsonNode body(int ciphertext, int signature) {
        return MAPPER.createObjectNode().put("ciphertext", new byte[ciphertext]).put("signature", new byte[signature]);
    }

    private static Packet packet(PacketType type, JsonNode body) {
        return new Packet(type, SOURCE, DESTINATION, ID, 1, List.of(SOURCE, DESTINATION), 1, body);
    }

    private static void rejectPacket(Packet value) throws IOException {
        try {
            CODEC.decodePayload(MAPPER.writeValueAsBytes(value));
            throw new AssertionError("Malformed profile frame accepted");
        } catch (IOException expected) {
        }
        try {
            CODEC.encodePayload(value);
            throw new AssertionError("Malformed profile frame emitted");
        } catch (IOException expected) {
        }
    }

    @Test
    void frameBudgetIsEnforced() throws IOException {
        Packet query = packet(PacketType.PROFILE_QUERY, body(30, 64));
        byte[] queryFrame = CODEC.encodePayload(query);
        assertTrue(CODEC.decodePayload(queryFrame).type() == PacketType.PROFILE_QUERY, "Valid query rejected");
        var path = new ArrayList<String>();
        path.add(SOURCE);
        for (int i = 1; i < NetworkLimits.MAX_HOPS; i++)
            path.add("%064x".formatted(i));
        path.add(DESTINATION);
        Packet maximum = new Packet(PacketType.PROFILE_RESULT, SOURCE, DESTINATION, ID, NetworkLimits.MAX_HOPS, path, 1,
                body(ProfilePayload.MAX_CIPHERTEXT, 64));
        byte[] maximumFrame = CODEC.encodePayload(maximum);
        Packet decoded = CODEC.decodePayload(maximumFrame);
        int cost = ProfilePayload.frameBudgetBytes(decoded.type(), decoded.payload());
        assertTrue(
                cost == ProfilePayload.frameBudgetBytes(maximum.type(), maximum.payload())
                        && maximumFrame.length + FrameCodec.HEADER_SIZE <= cost && cost < NetworkLimits.MAX_FRAME_BYTES,
                "Largest routed profile exceeds frame allowance");
        assertTrue(JsonDecoding.tree(MAPPER, decoded.payload(), ProfilePayload.class)
                .ciphertext().length == ProfilePayload.MAX_CIPHERTEXT, "Maximum ciphertext changed");
        rejectPacket(packet(PacketType.PROFILE_QUERY, body(31, 64)));
        rejectPacket(packet(PacketType.PROFILE_RESULT, body(30, 64)));
        rejectPacket(packet(PacketType.PROFILE_RESULT, body(ProfilePayload.MAX_CIPHERTEXT + 1, 64)));
        rejectPacket(packet(PacketType.PROFILE_RESULT, body(31, 63)));
        rejectPacket(packet(PacketType.PROFILE_RESULT,
                MAPPER.createObjectNode().put("ciphertext", "AAAA").put("signature", new byte[64]).put("extra", 1)));
        rejectPacket(packet(PacketType.PROFILE_RESULT,
                MAPPER.createObjectNode().put("ciphertext", 12).put("signature", new byte[64])));
        String padded = " ".repeat(4096) + new String(queryFrame, StandardCharsets.UTF_8);
        try {
            CODEC.decodePayload(padded.getBytes(StandardCharsets.UTF_8));
            throw new AssertionError("Padded profile frame accepted");
        } catch (IOException expected) {
        }
        assertTrue(ProfileTrafficBudget.connection().admit(cost) && ProfileTrafficBudget.global().admit(cost),
                "Maximum profile cannot pass fresh traffic budgets");
    }

    private static void checkBudgets() {
        var count = new ProfileTrafficBudget(new TokenBucket(2, 0.000001), new TokenBucket(100, 0.000001));
        assertTrue(count.admit(1) && count.admit(1) && !count.admit(1), "Profile packet budget failed");
        var bytes = new ProfileTrafficBudget(new TokenBucket(10, 0.000001), new TokenBucket(100, 0.000001));
        assertTrue(bytes.admit(60) && bytes.admit(40) && !bytes.admit(1), "Profile byte budget failed");
        var independent = new ProfileTrafficBudget(new TokenBucket(1, 0.000001), new TokenBucket(100, 0.000001));
        assertTrue(independent.admit(100) && !independent.admit(1), "Independent profile budget failed");
    }

    private static byte[] profile(String description, String status, int avatarBytes) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            output.writeByte(1);
            output.writeBoolean(true);
            output.writeLong(1);
            output.writeUTF(description);
            output.writeUTF(status);
            output.writeInt(avatarBytes);
        }
        return bytes.toByteArray();
    }

    private static void rejectProfile(byte[] data) throws IOException {
        try {
            ProfileWire.decode(data);
            throw new AssertionError("Oversized profile accepted");
        } catch (IOException expected) {
        }
    }

    private static void rejectAvatar(byte[] data) throws IOException {
        try {
            ImageCompression.validateProfileAvatar(data);
            throw new AssertionError("Invalid avatar accepted");
        } catch (IOException expected) {
        }
    }

    @Test
    void oversizeFieldsAndAvatarsAreRejected() throws IOException {
        String description = "\ud83d\ude00".repeat(ProfileLimits.MAX_DESCRIPTION_CODE_POINTS);
        String status = "\ud83d\ude00".repeat(ProfileLimits.MAX_STATUS_CODE_POINTS);
        var value = new ProfileDetails(description, status, null, ProfileDetails.Visibility.PUBLIC, 1);
        var decoded = ProfileWire.decode(ProfileWire.encode(Optional.<ProfileDetails>of(value))).orElseThrow();
        assertTrue(description.equals(decoded.description()) && status.equals(decoded.status()),
                "Unicode boundary changed");
        rejectProfile(profile(description + "a", status, 0));
        rejectProfile(profile(description, status + "a", 0));
        rejectProfile(profile(" ".repeat(ProfileLimits.MAX_DESCRIPTION_CODE_POINTS + 1), "", 0));
        rejectProfile(profile("", "", ProfileLimits.MAX_AVATAR_BYTES + 1));
        rejectProfile(new byte[ProfileLimits.MAX_PLAINTEXT_BYTES + 1]);
        String name = "a".repeat(64);
        var announcement = new PeerAnnouncePayload(SOURCE, new byte[1], name, "127.0.0.1", 57725, 1, new byte[64]);
        assertTrue(name.equals(announcement.displayName()), "Maximum display name rejected");
        try {
            new PeerAnnouncePayload(SOURCE, new byte[1], name + "a", "127.0.0.1", 57725, 1, new byte[64]);
            throw new AssertionError("Oversized display name accepted");
        } catch (IllegalArgumentException expected) {
        }
        rejectAvatar(new byte[ProfileLimits.MAX_AVATAR_BYTES + 1]);
        var image = new BufferedImage(ProfileLimits.MAX_AVATAR_EDGE + 1, 1, BufferedImage.TYPE_INT_RGB);
        var bytes = new ByteArrayOutputStream();
        try {
            assertTrue(ImageIO.write(image, "png", bytes), "PNG writer missing");
        } finally {
            image.flush();
        }
        assertTrue(bytes.size() < ProfileLimits.MAX_AVATAR_BYTES, "Dimension fixture too large in bytes");
        rejectAvatar(bytes.toByteArray());
        rejectAvatar("<svg xmlns='http://www.w3.org/2000/svg'/>".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void boundsProfileFieldsAndFrames() throws Exception {
        checkBudgets();
    }
}
