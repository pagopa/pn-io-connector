package it.pagopa.pn.ioconnector.service.webhook;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static it.pagopa.pn.ioconnector.service.webhook.WebhookTestSupport.secret;
import static it.pagopa.pn.ioconnector.service.webhook.WebhookTestSupport.sign;
import static org.assertj.core.api.Assertions.assertThat;

class IoWebhookSignatureVerifierTest {

    private static final Instant NOW = Instant.parse("2026-12-10T10:00:00Z");
    private static final String WEBHOOK_ID = "msg_2Lh9KRb0pzN4LePd3XiA4v2Ay4B";
    private static final String BODY = "[{\"eventType\":\"message.status.processed\",\"messageId\":\"01ABC\"}]";
    private static final String SECRET_A = secret((byte) 1);
    private static final String SECRET_B = secret((byte) 2);

    private final IoWebhookSignatureVerifier verifier =
            new IoWebhookSignatureVerifier(Clock.fixed(NOW, ZoneOffset.UTC));

    private static String timestamp(Instant instant) {
        return String.valueOf(instant.getEpochSecond());
    }

    private static byte[] bytes(String body) {
        return body.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void isSignatureValid_correctSignature_returnsTrue() {
        String ts = timestamp(NOW);

        assertThat(verifier.isSignatureValid(WEBHOOK_ID, ts, bytes(BODY),
                sign(SECRET_A, WEBHOOK_ID, ts, BODY), List.of(SECRET_A))).isTrue();
    }

    @Test
    void isSignatureValid_wrongSecret_returnsFalse() {
        String ts = timestamp(NOW);

        assertThat(verifier.isSignatureValid(WEBHOOK_ID, ts, bytes(BODY),
                sign(SECRET_B, WEBHOOK_ID, ts, BODY), List.of(SECRET_A))).isFalse();
    }

    @Test
    void isSignatureValid_alteredBody_returnsFalse() {
        String ts = timestamp(NOW);

        assertThat(verifier.isSignatureValid(WEBHOOK_ID, ts, bytes(BODY + " "),
                sign(SECRET_A, WEBHOOK_ID, ts, BODY), List.of(SECRET_A))).isFalse();
    }

    @Test
    void isSignatureValid_alteredWebhookIdOrTimestamp_returnsFalse() {
        String ts = timestamp(NOW);
        String signature = sign(SECRET_A, WEBHOOK_ID, ts, BODY);

        assertThat(verifier.isSignatureValid("msg_other", ts, bytes(BODY), signature, List.of(SECRET_A))).isFalse();
        assertThat(verifier.isSignatureValid(WEBHOOK_ID, timestamp(NOW.plusSeconds(1)), bytes(BODY), signature,
                List.of(SECRET_A))).isFalse();
    }

    @Test
    void isSignatureValid_twoSignaturesSecondMatches_returnsTrue() {
        String ts = timestamp(NOW);
        String header = sign(SECRET_B, WEBHOOK_ID, ts, BODY) + " " + sign(SECRET_A, WEBHOOK_ID, ts, BODY);

        assertThat(verifier.isSignatureValid(WEBHOOK_ID, ts, bytes(BODY), header, List.of(SECRET_A))).isTrue();
    }

    @Test
    void isSignatureValid_twoSecretsDuringRotation_matchesWithEither() {
        String ts = timestamp(NOW);

        assertThat(verifier.isSignatureValid(WEBHOOK_ID, ts, bytes(BODY),
                sign(SECRET_A, WEBHOOK_ID, ts, BODY), List.of(SECRET_A, SECRET_B))).isTrue();
        assertThat(verifier.isSignatureValid(WEBHOOK_ID, ts, bytes(BODY),
                sign(SECRET_B, WEBHOOK_ID, ts, BODY), List.of(SECRET_A, SECRET_B))).isTrue();
    }

    @Test
    void isSignatureValid_twoSecretsTwoSignatures_returnsTrue() {
        String ts = timestamp(NOW);
        String header = sign(SECRET_A, WEBHOOK_ID, ts, BODY) + " " + sign(SECRET_B, WEBHOOK_ID, ts, BODY);

        assertThat(verifier.isSignatureValid(WEBHOOK_ID, ts, bytes(BODY), header, List.of(SECRET_B))).isTrue();
    }

    @Test
    void isSignatureValid_onlyDifferentVersion_returnsFalse() {
        String ts = timestamp(NOW);
        String v2 = sign(SECRET_A, WEBHOOK_ID, ts, BODY).replaceFirst("^v1,", "v2,");

        assertThat(verifier.isSignatureValid(WEBHOOK_ID, ts, bytes(BODY), v2, List.of(SECRET_A))).isFalse();
    }

    @Test
    void isSignatureValid_differentVersionAlongsideV1_ignoresOtherVersion() {
        String ts = timestamp(NOW);
        String v1 = sign(SECRET_A, WEBHOOK_ID, ts, BODY);
        String header = v1.replaceFirst("^v1,", "v2,") + " " + v1;

        assertThat(verifier.isSignatureValid(WEBHOOK_ID, ts, bytes(BODY), header, List.of(SECRET_A))).isTrue();
    }

    @Test
    void isSignatureValid_noSecrets_returnsFalse() {
        String ts = timestamp(NOW);

        assertThat(verifier.isSignatureValid(WEBHOOK_ID, ts, bytes(BODY),
                sign(SECRET_A, WEBHOOK_ID, ts, BODY), List.of())).isFalse();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "v1", "v1,", "v1,%%%not-base64%%%", "garbage", "v1,AAAA"})
    void isSignatureValid_malformedHeader_returnsFalseWithoutThrowing(String header) {
        assertThat(verifier.isSignatureValid(WEBHOOK_ID, timestamp(NOW), bytes(BODY), header, List.of(SECRET_A)))
                .isFalse();
    }

    @Test
    void isSignatureValid_nonAsciiBody_isVerifiedOnTransmittedUtf8Bytes() {
        String body = "[{\"eventType\":\"message.status.rejected\",\"rejectionReason\":\"destinatario non è raggiungibile\"}]";
        String ts = timestamp(NOW);
        byte[] transmitted = body.getBytes(StandardCharsets.UTF_8);
        String signature = sign(SECRET_A, WEBHOOK_ID, ts, transmitted);

        assertThat(verifier.isSignatureValid(WEBHOOK_ID, ts, transmitted, signature, List.of(SECRET_A))).isTrue();
        assertThat(verifier.isSignatureValid(WEBHOOK_ID, ts, body.getBytes(StandardCharsets.ISO_8859_1), signature,
                List.of(SECRET_A))).isFalse();
    }

    @Test
    void isTimestampWithinTolerance_now_returnsTrue() {
        assertThat(verifier.isTimestampWithinTolerance(timestamp(NOW))).isTrue();
    }

    @Test
    void isTimestampWithinTolerance_exactlyFiveMinutesInPastOrFuture_returnsTrue() {
        assertThat(verifier.isTimestampWithinTolerance(timestamp(NOW.minusSeconds(300)))).isTrue();
        assertThat(verifier.isTimestampWithinTolerance(timestamp(NOW.plusSeconds(300)))).isTrue();
    }

    @Test
    void isTimestampWithinTolerance_overFiveMinutesInPast_returnsFalse() {
        assertThat(verifier.isTimestampWithinTolerance(timestamp(NOW.minusSeconds(301)))).isFalse();
    }

    @Test
    void isTimestampWithinTolerance_overFiveMinutesInFuture_returnsFalse() {
        assertThat(verifier.isTimestampWithinTolerance(timestamp(NOW.plusSeconds(301)))).isFalse();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"abc", "12.5", "2026-12-10T10:00:00Z", "99999999999999999999999999"})
    void isTimestampWithinTolerance_notANumber_returnsFalse(String value) {
        assertThat(verifier.isTimestampWithinTolerance(value)).isFalse();
    }

    @Test
    void isSignatureValid_specificationVector_matchesPrecomputedSignature() {
        String specSecret = "whsec_AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=";
        String specWebhookId = "5a0c6f1e-2b7d-4c39-9f0a-8e1d3b6c7a21";
        String specTimestamp = "1792055702";
        String specBody = "[{\"eventId\":\"9c5e62a9-4d94-4f67-92fc-9bb7de4f2010\",\"eventType\":\"message.status.processed\","
                + "\"occurredAt\":\"2026-10-15T09:15:00.000Z\",\"serviceId\":\"01M750R4WTFCV3TBM7Q8ZENRWC\","
                + "\"message\":{\"messageId\":\"01ARZ3NDEKTSV4RRFFQ69G5FAV\",\"status\":\"PROCESSED\"}}]";
        String expectedSignature = "v1,hA8QeKiUarUB4dvEILwhj2StS2dE1jZAIj26ItsnZhk=";

        assertThat(verifier.isSignatureValid(specWebhookId, specTimestamp, bytes(specBody), expectedSignature,
                List.of(specSecret))).isTrue();
        assertThat(verifier.isSignatureValid(specWebhookId, specTimestamp, bytes(specBody + " "), expectedSignature,
                List.of(specSecret))).isFalse();
    }
}
