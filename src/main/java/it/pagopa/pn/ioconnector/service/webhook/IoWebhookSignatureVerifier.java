package it.pagopa.pn.ioconnector.service.webhook;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

public class IoWebhookSignatureVerifier {

    static final Duration TIMESTAMP_TOLERANCE = Duration.ofMinutes(5);
    private static final String SECRET_PREFIX = "whsec_";
    private static final String SIGNATURE_VERSION_PREFIX = "v1,";
    private static final String HMAC_ALGORITHM = "HmacSHA256";

    private final Clock clock;

    public IoWebhookSignatureVerifier(Clock clock) {
        this.clock = clock;
    }

    public boolean isTimestampWithinTolerance(String webhookTimestamp) {
        if (webhookTimestamp == null) {
            return false;
        }
        try {
            long timestamp = Long.parseLong(webhookTimestamp.trim());
            long difference = Math.abs(Math.subtractExact(clock.instant().getEpochSecond(), timestamp));
            return difference <= TIMESTAMP_TOLERANCE.getSeconds();
        } catch (NumberFormatException | ArithmeticException e) {
            return false;
        }
    }

    public boolean isSignatureValid(String webhookId, String webhookTimestamp, byte[] body,
                                    String webhookSignature, List<String> secrets) {
        if (webhookId == null || webhookTimestamp == null || body == null || secrets == null) {
            return false;
        }
        List<byte[]> receivedSignatures = parseSignatures(webhookSignature);
        if (receivedSignatures.isEmpty()) {
            return false;
        }
        byte[] prefix = (webhookId + "." + webhookTimestamp + ".").getBytes(StandardCharsets.UTF_8);
        byte[] signedContent = new byte[prefix.length + body.length];
        System.arraycopy(prefix, 0, signedContent, 0, prefix.length);
        System.arraycopy(body, 0, signedContent, prefix.length, body.length);
        boolean valid = false;
        for (String secret : secrets) {
            byte[] expected = computeSignature(secret, signedContent);
            if (expected == null) {
                continue;
            }
            for (byte[] received : receivedSignatures) {
                valid |= MessageDigest.isEqual(expected, received);
            }
        }
        return valid;
    }

    private List<byte[]> parseSignatures(String webhookSignature) {
        List<byte[]> signatures = new ArrayList<>();
        if (webhookSignature == null || webhookSignature.isBlank()) {
            return signatures;
        }
        for (String token : webhookSignature.trim().split("\\s+")) {
            if (!token.startsWith(SIGNATURE_VERSION_PREFIX)) {
                continue;
            }
            try {
                signatures.add(Base64.getDecoder().decode(token.substring(SIGNATURE_VERSION_PREFIX.length())));
            } catch (IllegalArgumentException e) {
                continue;
            }
        }
        return signatures;
    }

    private byte[] computeSignature(String secret, byte[] signedContent) {
        if (secret == null || !secret.startsWith(SECRET_PREFIX)) {
            return null;
        }
        try {
            byte[] key = Base64.getDecoder().decode(secret.substring(SECRET_PREFIX.length()));
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(key, HMAC_ALGORITHM));
            return mac.doFinal(signedContent);
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            return null;
        }
    }
}
