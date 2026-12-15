package it.pagopa.pn.ioconnector.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ch.qos.logback.classic.Level;
import it.pagopa.pn.commons.exceptions.PnInternalException;
import it.pagopa.pn.ioconnector.config.IoServiceConfigurationResolver;
import it.pagopa.pn.ioconnector.config.IoWebhookServiceState;
import it.pagopa.pn.ioconnector.exceptions.PnIoConnectorExceptionCodes;
import it.pagopa.pn.ioconnector.middleware.queue.producer.SqsIoWebhookEventProducer;
import it.pagopa.pn.ioconnector.service.webhook.IoWebhookSignatureVerifier;
import it.pagopa.pn.ioconnector.springbootcfg.PnErrorWebExceptionHandlerActivation;
import it.pagopa.pn.ioconnector.springbootcfg.SpringAnalyzerActivation;
import it.pagopa.pn.ioconnector.utils.LogEventCaptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static it.pagopa.pn.ioconnector.service.webhook.WebhookTestSupport.secret;
import static it.pagopa.pn.ioconnector.service.webhook.WebhookTestSupport.sign;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = IoWebhookController.class)
@Import({PnErrorWebExceptionHandlerActivation.class, IoWebhookControllerTest.FixedClockConfig.class})
class IoWebhookControllerTest {

    private static final Instant NOW = Instant.parse("2026-12-10T10:00:00Z");
    private static final String SERVICE_ID = "SVC-001";
    private static final String WEBHOOK_ID = "msg_2Lh9KRb0pzN4LePd3XiA4v2Ay4B";
    private static final String SECRET_A = secret((byte) 1);
    private static final String SECRET_B = secret((byte) 2);
    private static final String TS = String.valueOf(NOW.getEpochSecond());
    private static final String PROCESSED = "{\"eventType\":\"message.status.processed\",\"messageId\":\"01A\",\"serviceId\":\"SVC-001\"}";

    @TestConfiguration
    static class FixedClockConfig {
        @Bean
        IoWebhookSignatureVerifier ioWebhookSignatureVerifier() {
            return new IoWebhookSignatureVerifier(Clock.fixed(NOW, ZoneOffset.UTC));
        }
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;

    @MockitoBean private IoServiceConfigurationResolver resolver;
    @MockitoBean private SqsIoWebhookEventProducer producer;
    @MockitoBean private SpringAnalyzerActivation springAnalyzerActivation;

    private void givenState(IoWebhookServiceState state, String... secrets) {
        when(resolver.getWebhookState(SERVICE_ID)).thenReturn(state);
        when(resolver.getWebhookSecrets(SERVICE_ID)).thenReturn(List.of(secrets));
    }

    private ResultActions send(String body, String signature) throws Exception {
        return send(body.getBytes(StandardCharsets.UTF_8), WEBHOOK_ID, TS, signature, MediaType.APPLICATION_JSON_VALUE);
    }

    private ResultActions send(byte[] body, String webhookId, String timestamp, String signature, String contentType)
            throws Exception {
        MockHttpServletRequestBuilder request = post("/io-connector/webhook/" + SERVICE_ID)
                .contentType(contentType)
                .content(body);
        if (webhookId != null) {
            request.header("webhook-id", webhookId);
        }
        if (timestamp != null) {
            request.header("webhook-timestamp", timestamp);
        }
        if (signature != null) {
            request.header("webhook-signature", signature);
        }
        return mockMvc.perform(request);
    }

    private ResultActions sendSigned(String body, String secret) throws Exception {
        return send(body, sign(secret, WEBHOOK_ID, TS, body));
    }

    private static String array(String... events) {
        return "[" + String.join(",", events) + "]";
    }

    private List<JsonNode> capturedEvents() {
        ArgumentCaptor<List<JsonNode>> captor = ArgumentCaptor.forClass(List.class);
        verify(producer).sendEvents(eq(SERVICE_ID), captor.capture());
        return captor.getValue();
    }

    private void verifyMetrics(String metricServiceId, int received, int rejected) {
        verify(springAnalyzerActivation, times(received)).recordWebhookCallReceived(metricServiceId);
        verify(springAnalyzerActivation, times(rejected)).recordWebhookSignatureRejected(metricServiceId);
        verifyNoMoreInteractions(springAnalyzerActivation);
    }

    @Test
    void receive_manyUnknownServiceIds_metricsNeverUseThePathValue() throws Exception {
        for (int i = 0; i < 5; i++) {
            String unknownId = "RANDOM-" + i;
            when(resolver.getWebhookState(unknownId)).thenReturn(IoWebhookServiceState.NOT_CONFIGURED);
            mockMvc.perform(post("/io-connector/webhook/" + unknownId)
                    .contentType(MediaType.APPLICATION_JSON_VALUE)
                    .content("[]")).andExpect(status().isUnauthorized());
        }

        verifyMetrics(SpringAnalyzerActivation.UNCONFIGURED_SERVICE_ID, 5, 5);
    }

    @Test
    void receive_serviceNotConfiguredWithoutHeaders_returns401CountedUnderUnconfigured() throws Exception {
        givenState(IoWebhookServiceState.NOT_CONFIGURED);

        send("[]".getBytes(StandardCharsets.UTF_8), null, null, null, MediaType.APPLICATION_JSON_VALUE)
                .andExpect(status().isUnauthorized());

        verifyMetrics(SpringAnalyzerActivation.UNCONFIGURED_SERVICE_ID, 1, 1);
        verifyNoInteractions(producer);
    }

    @Test
    void receive_serviceInParameterWithFlagOffAndNoSecret_returns401CountedUnderRealServiceId() throws Exception {
        givenState(IoWebhookServiceState.NOT_CONFIGURED);
        when(resolver.isServiceConfigured(SERVICE_ID)).thenReturn(true);

        sendSigned(array(PROCESSED), SECRET_A).andExpect(status().isUnauthorized());

        verifyMetrics(SERVICE_ID, 1, 1);
        verifyNoInteractions(producer);
    }

    @Test
    void receive_serviceNotConfigured_returns401WithoutCheckingSignatureOrWriting() throws Exception {
        givenState(IoWebhookServiceState.NOT_CONFIGURED);

        sendSigned(array(PROCESSED), SECRET_A).andExpect(status().isUnauthorized());

        verifyNoInteractions(producer);
        verifyMetrics(SpringAnalyzerActivation.UNCONFIGURED_SERVICE_ID, 1, 1);
    }

    @Test
    void receive_serviceMisconfigured_returns503() throws Exception {
        givenState(IoWebhookServiceState.MISCONFIGURED);

        try (LogEventCaptor captor = LogEventCaptor.attachToAllApplicationLoggers()) {
            sendSigned(array(PROCESSED), SECRET_A).andExpect(status().isServiceUnavailable());

            assertThat(captor.hasEvent(Level.WARN, SERVICE_ID, WEBHOOK_ID)).isTrue();
        }

        verifyNoInteractions(producer);
        verifyMetrics(SERVICE_ID, 1, 0);
    }

    @Test
    void receive_validSignatureActive_returns204AndWritesEvent() throws Exception {
        givenState(IoWebhookServiceState.ACTIVE, SECRET_A);

        sendSigned(array(PROCESSED), SECRET_A).andExpect(status().isNoContent());

        assertThat(capturedEvents()).containsExactly(objectMapper.readTree(PROCESSED));
        verifyMetrics(SERVICE_ID, 1, 0);
    }

    @Test
    void receive_wrongSignature_returns401() throws Exception {
        givenState(IoWebhookServiceState.ACTIVE, SECRET_A);

        sendSigned(array(PROCESSED), SECRET_B).andExpect(status().isUnauthorized());

        verifyNoInteractions(producer);
        verifyMetrics(SERVICE_ID, 1, 1);
    }

    @ParameterizedTest
    @ValueSource(longs = {-301, 301})
    void receive_timestampOutsideTolerance_returns401(long offsetSeconds) throws Exception {
        givenState(IoWebhookServiceState.ACTIVE, SECRET_A);
        String body = array(PROCESSED);
        String ts = String.valueOf(NOW.getEpochSecond() + offsetSeconds);

        send(body.getBytes(StandardCharsets.UTF_8), WEBHOOK_ID, ts, sign(SECRET_A, WEBHOOK_ID, ts, body),
                MediaType.APPLICATION_JSON_VALUE).andExpect(status().isUnauthorized());

        verifyNoInteractions(producer);
        verifyMetrics(SERVICE_ID, 1, 1);
    }

    @Test
    void receive_timestampNotNumeric_returns401() throws Exception {
        givenState(IoWebhookServiceState.ACTIVE, SECRET_A);
        String body = array(PROCESSED);

        send(body.getBytes(StandardCharsets.UTF_8), WEBHOOK_ID, "abc", sign(SECRET_A, WEBHOOK_ID, "abc", body),
                MediaType.APPLICATION_JSON_VALUE).andExpect(status().isUnauthorized());
    }

    @Test
    void receive_missingHeaders_return401() throws Exception {
        givenState(IoWebhookServiceState.ACTIVE, SECRET_A);
        byte[] body = array(PROCESSED).getBytes(StandardCharsets.UTF_8);
        String signature = sign(SECRET_A, WEBHOOK_ID, TS, body);
        String json = MediaType.APPLICATION_JSON_VALUE;

        send(body, null, TS, signature, json).andExpect(status().isUnauthorized());
        send(body, WEBHOOK_ID, null, signature, json).andExpect(status().isUnauthorized());
        send(body, WEBHOOK_ID, TS, null, json).andExpect(status().isUnauthorized());
        send(body, null, null, null, json).andExpect(status().isUnauthorized());

        verifyNoInteractions(producer);
        verifyMetrics(SERVICE_ID, 4, 4);
    }

    @Test
    void receive_registeredInactiveValidSignature_returns204AndWritesEvent() throws Exception {
        givenState(IoWebhookServiceState.REGISTERED_INACTIVE, SECRET_A);

        sendSigned(array(PROCESSED), SECRET_A).andExpect(status().isNoContent());

        assertThat(capturedEvents()).containsExactly(objectMapper.readTree(PROCESSED));
    }

    @Test
    void receive_registeredInactiveNotArrayBody_returns400() throws Exception {
        givenState(IoWebhookServiceState.REGISTERED_INACTIVE, SECRET_A);

        sendSigned("{}", SECRET_A).andExpect(status().isBadRequest());

        verifyNoInteractions(producer);
        verifyMetrics(SERVICE_ID, 1, 0);
    }

    @Test
    void receive_registeredInactiveInvalidSignature_returns401() throws Exception {
        givenState(IoWebhookServiceState.REGISTERED_INACTIVE, SECRET_A);

        sendSigned(array(PROCESSED), SECRET_B).andExpect(status().isUnauthorized());

        verifyNoInteractions(producer);
    }

    @Test
    void receive_messageTestWithRandomServiceId_isDiscardedWith204() throws Exception {
        givenState(IoWebhookServiceState.ACTIVE, SECRET_A);
        String test = "{\"eventType\":\"message.test\",\"serviceId\":\"RANDOM-UUID-1234\"}";

        sendSigned(array(test), SECRET_A).andExpect(status().isNoContent());

        verify(producer, never()).sendEvents(any(), anyList());
    }

    @Test
    void receive_serviceIdInBodyDifferentFromPath_isDiscardedOthersKept() throws Exception {
        givenState(IoWebhookServiceState.ACTIVE, SECRET_A);
        String other = "{\"eventType\":\"message.status.processed\",\"messageId\":\"01B\",\"serviceId\":\"SVC-OTHER\"}";

        sendSigned(array(other, PROCESSED), SECRET_A).andExpect(status().isNoContent());

        assertThat(capturedEvents()).containsExactly(objectMapper.readTree(PROCESSED));
    }

    @Test
    void receive_onlyEventsOfOtherServices_returns204WithoutWriting() throws Exception {
        givenState(IoWebhookServiceState.ACTIVE, SECRET_A);
        String other = "{\"eventType\":\"message.status.processed\",\"serviceId\":\"SVC-OTHER\"}";

        sendSigned(array(other), SECRET_A).andExpect(status().isNoContent());

        verify(producer, never()).sendEvents(any(), anyList());
    }

    @Test
    void receive_unknownEventTypeAndElementWithoutEventType_areDiscardedWith204() throws Exception {
        givenState(IoWebhookServiceState.ACTIVE, SECRET_A);
        String unknown = "{\"eventType\":\"message.something.new\",\"serviceId\":\"SVC-001\"}";
        String noType = "{\"serviceId\":\"SVC-001\",\"messageId\":\"01C\"}";

        sendSigned(array(unknown, noType), SECRET_A).andExpect(status().isNoContent());

        verify(producer, never()).sendEvents(any(), anyList());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "message.status.accepted", "message.status.throttled", "message.status.processed",
            "message.status.failed", "message.status.rejected", "message.read.true", "message.read.false"})
    void receive_recognizedEventType_isWritten(String eventType) throws Exception {
        givenState(IoWebhookServiceState.ACTIVE, SECRET_A);
        String event = "{\"eventType\":\"" + eventType + "\",\"serviceId\":\"SVC-001\",\"messageId\":\"01D\"}";

        sendSigned(array(event), SECRET_A).andExpect(status().isNoContent());

        assertThat(capturedEvents()).containsExactly(objectMapper.readTree(event));
    }

    @Test
    void receive_newFieldsAndTypes_areForwardedAsReceivedWith204() throws Exception {
        givenState(IoWebhookServiceState.ACTIVE, SECRET_A);
        String event = "{\"eventType\":\"message.status.processed\",\"serviceId\":\"SVC-001\","
                + "\"brandNewField\":{\"a\":[1,2,{\"b\":null}]},\"count\":12.5,\"flag\":\"yes\"}";

        sendSigned(array(event), SECRET_A).andExpect(status().isNoContent());

        assertThat(capturedEvents()).containsExactly(objectMapper.readTree(event));
    }

    @Test
    void receive_mixedBatch_writesOnlyRecognizedEventsOfTheService() throws Exception {
        givenState(IoWebhookServiceState.ACTIVE, SECRET_A);
        String test = "{\"eventType\":\"message.test\",\"serviceId\":\"RANDOM\"}";
        String unknown = "{\"eventType\":\"message.unknown\",\"serviceId\":\"SVC-001\"}";
        String other = "{\"eventType\":\"message.read.true\",\"serviceId\":\"SVC-OTHER\"}";
        String read = "{\"eventType\":\"message.read.true\",\"serviceId\":\"SVC-001\",\"messageId\":\"01E\"}";

        sendSigned(array(test, unknown, PROCESSED, other, read), SECRET_A).andExpect(status().isNoContent());

        assertThat(capturedEvents()).containsExactly(objectMapper.readTree(PROCESSED), objectMapper.readTree(read));
    }

    @Test
    void receive_emptyArray_returns204WithoutWriting() throws Exception {
        givenState(IoWebhookServiceState.ACTIVE, SECRET_A);

        sendSigned("[]", SECRET_A).andExpect(status().isNoContent());

        verify(producer, never()).sendEvents(any(), anyList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "\"text\"", "12", "null", "[1]", "[[]]", "[\"x\"]", "not json", "[{\"eventType\":\"message.read.true\"}, 5]"})
    void receive_bodyNotArrayOfObjects_returns400AfterSignatureCheck(String body) throws Exception {
        givenState(IoWebhookServiceState.ACTIVE, SECRET_A);

        sendSigned(body, SECRET_A).andExpect(status().isBadRequest());

        verifyNoInteractions(producer);
    }

    @Test
    void receive_notArrayBodyWithWrongSignature_returns401NotBadRequest() throws Exception {
        givenState(IoWebhookServiceState.ACTIVE, SECRET_A);

        sendSigned("{}", SECRET_B).andExpect(status().isUnauthorized());
    }

    @Test
    void receive_queueWriteFails_returns500() throws Exception {
        givenState(IoWebhookServiceState.ACTIVE, SECRET_A);
        doThrow(new PnInternalException("queue failure",
                PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_WEBHOOK_QUEUE_ERROR))
                .when(producer).sendEvents(eq(SERVICE_ID), anyList());

        try (LogEventCaptor captor = LogEventCaptor.attachToAllApplicationLoggers()) {
            sendSigned(array(PROCESSED), SECRET_A).andExpect(status().isInternalServerError());

            assertThat(captor.events().stream().filter(e -> e.getLevel() == Level.ERROR)).hasSize(1);
        }
    }

    @Test
    void receive_unexpectedRuntimeFailureInQueueWrite_returns500() throws Exception {
        givenState(IoWebhookServiceState.ACTIVE, SECRET_A);
        doThrow(new IllegalStateException("boom")).when(producer).sendEvents(eq(SERVICE_ID), anyList());

        sendSigned(array(PROCESSED), SECRET_A).andExpect(status().isInternalServerError());

        verifyMetrics(SERVICE_ID, 1, 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/json", "application/json; charset=UTF-8"})
    void receive_nonAsciiBody_isVerifiedOnTransmittedBytesAndForwardedIntact(String contentType) throws Exception {
        givenState(IoWebhookServiceState.ACTIVE, SECRET_A);
        String event = "{\"eventType\":\"message.status.rejected\",\"serviceId\":\"SVC-001\","
                + "\"rejectionReason\":\"destinatario non è raggiungibile\"}";
        byte[] transmitted = array(event).getBytes(StandardCharsets.UTF_8);

        send(transmitted, WEBHOOK_ID, TS, sign(SECRET_A, WEBHOOK_ID, TS, transmitted), contentType)
                .andExpect(status().isNoContent());

        List<JsonNode> events = capturedEvents();
        assertThat(events).hasSize(1);
        assertThat(events.get(0).get("rejectionReason").asText()).isEqualTo("destinatario non è raggiungibile");
    }

    @Test
    void receive_bodyWithWhitespaceAndFormatting_isVerifiedOnExactTransmittedText() throws Exception {
        givenState(IoWebhookServiceState.ACTIVE, SECRET_A);
        String formatted = "[ {  \"eventType\" : \"message.read.true\",\n \"serviceId\":\"SVC-001\" } ]";

        sendSigned(formatted, SECRET_A).andExpect(status().isNoContent());

        assertThat(capturedEvents()).hasSize(1);
    }

    @Test
    void receive_neverLogsSecretsSignatureOrBody() throws Exception {
        givenState(IoWebhookServiceState.ACTIVE, SECRET_A);
        String sensitiveEvent = "{\"eventType\":\"message.status.rejected\",\"serviceId\":\"SVC-001\","
                + "\"rejectionReason\":\"SENSITIVE-REASON\"}";
        String body = array(sensitiveEvent);
        String goodSignature = sign(SECRET_A, WEBHOOK_ID, TS, body);
        String badSignature = sign(SECRET_B, WEBHOOK_ID, TS, body);

        try (LogEventCaptor captor = LogEventCaptor.attachToAllApplicationLoggers()) {
            send(body, goodSignature).andExpect(status().isNoContent());
            send(body, badSignature).andExpect(status().isUnauthorized());
            send("{}", sign(SECRET_A, WEBHOOK_ID, TS, "{}")).andExpect(status().isBadRequest());

            assertThat(captor.events()).isNotEmpty();
            assertThat(captor.anyEventContains(SECRET_A)).isFalse();
            assertThat(captor.anyEventContains(SECRET_B)).isFalse();
            assertThat(captor.anyEventContains(SECRET_A.substring("whsec_".length()))).isFalse();
            assertThat(captor.anyEventContains(goodSignature.substring(3))).isFalse();
            assertThat(captor.anyEventContains(badSignature.substring(3))).isFalse();
            assertThat(captor.anyEventContains("SENSITIVE-REASON")).isFalse();
        }
    }

    @Test
    void receive_logsServiceIdAndWebhookIdOnDiscard() throws Exception {
        givenState(IoWebhookServiceState.ACTIVE, SECRET_A);
        String other = "{\"eventType\":\"message.status.processed\",\"serviceId\":\"SVC-OTHER\"}";

        try (LogEventCaptor captor = LogEventCaptor.attachToAllApplicationLoggers()) {
            sendSigned(array(other), SECRET_A).andExpect(status().isNoContent());

            assertThat(captor.anyMessageContains(SERVICE_ID)).isTrue();
            assertThat(captor.anyMessageContains(WEBHOOK_ID)).isTrue();
        }
    }

    @Test
    void receive_discardedEventWithEventId_logsEventId() throws Exception {
        givenState(IoWebhookServiceState.ACTIVE, SECRET_A);
        String other = "{\"eventId\":\"EVT-OTHER-77\",\"eventType\":\"message.status.processed\",\"serviceId\":\"SVC-OTHER\"}";
        String unknown = "{\"eventId\":\"EVT-UNKNOWN-88\",\"eventType\":\"message.brand.new\",\"serviceId\":\"SVC-001\"}";

        try (LogEventCaptor captor = LogEventCaptor.attachToAllApplicationLoggers()) {
            sendSigned(array(other, unknown), SECRET_A).andExpect(status().isNoContent());

            assertThat(captor.anyMessageContains("EVT-OTHER-77")).isTrue();
            assertThat(captor.anyMessageContains("EVT-UNKNOWN-88")).isTrue();
        }
    }
}
