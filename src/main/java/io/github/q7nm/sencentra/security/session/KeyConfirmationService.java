package io.github.q7nm.sencentra.security.session;

import java.util.Arrays;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;

public class KeyConfirmationService {

    private static final String ALGORITHM = "HmacSHA256";
    private static final String DOMAIN = "SENCENTRA-KEY-CONFIRMATION-V1";

    public enum Phase {

        INITIATOR,
        RESPONDER
    }

    public byte[] createSendConfirmation(
            SessionKeys keys,
            String handshakeId,
            String initiatorId,
            String responderId,
            Phase phase) throws GeneralSecurityException {

        validateArguments(keys, handshakeId, initiatorId, responderId, phase);

        byte[] key = keys.sendKey();

        try {
            return calculate(
                    key,
                    handshakeId,
                    initiatorId,
                    responderId,
                    phase);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    public boolean verifyReceiveConfirmation(
            SessionKeys keys,
            String handshakeId,
            String initiatorId,
            String responderId,
            Phase phase,
            byte[] confirmation) throws GeneralSecurityException {

        validateArguments(keys, handshakeId, initiatorId, responderId, phase);

        if (confirmation == null || confirmation.length != 32) {
            return false;
        }

        byte[] key = keys.receiveKey();

        try {
            byte[] expected = calculate(
                    key,
                    handshakeId,
                    initiatorId,
                    responderId,
                    phase);

            try {
                return MessageDigest.isEqual(expected, confirmation);
            } finally {
                Arrays.fill(expected, (byte) 0);
            }
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    private byte[] calculate(
            byte[] key,
            String handshakeId,
            String initiatorId,
            String responderId,
            Phase phase) throws GeneralSecurityException {

        Mac mac = Mac.getInstance(ALGORITHM);
        mac.init(new SecretKeySpec(key, ALGORITHM));

        updateField(mac, DOMAIN);
        updateField(mac, handshakeId);
        updateField(mac, initiatorId);
        updateField(mac, responderId);
        updateField(mac, phase.name());

        return mac.doFinal();
    }

    private void updateField(Mac mac, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);

        mac.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
        mac.update(bytes);
    }

    private void validateArguments(
            SessionKeys keys,
            String handshakeId,
            String initiatorId,
            String responderId,
            Phase phase) {
        if (keys == null) {
            throw new IllegalArgumentException("Session keys must not be null");
        }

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

        if (phase == null) {
            throw new IllegalArgumentException("Phase must not be null");
        }
    }
}
