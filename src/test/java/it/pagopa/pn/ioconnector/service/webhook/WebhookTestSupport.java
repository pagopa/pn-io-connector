package it.pagopa.pn.ioconnector.service.webhook;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Base64;

public final class WebhookTestSupport {

    private WebhookTestSupport() {
    }

    public static String secret(byte fill) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, fill);
        return "whsec_" + Base64.getEncoder().encodeToString(bytes);
    }

    public static String sign(String secret, String webhookId, String webhookTimestamp, String body) {
        return sign(secret, webhookId, webhookTimestamp, body.getBytes(StandardCharsets.UTF_8));
    }

    public static String sign(String secret, String webhookId, String webhookTimestamp, byte[] body) {
        try {
            byte[] key = Base64.getDecoder().decode(secret.substring("whsec_".length()));
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            ByteArrayOutputStream content = new ByteArrayOutputStream();
            content.write((webhookId + "." + webhookTimestamp + ".").getBytes(StandardCharsets.UTF_8));
            content.write(body);
            return "v1," + Base64.getEncoder().encodeToString(mac.doFinal(content.toByteArray()));
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
