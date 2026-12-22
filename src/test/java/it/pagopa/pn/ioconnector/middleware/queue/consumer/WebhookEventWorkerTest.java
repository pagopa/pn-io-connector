package it.pagopa.pn.ioconnector.middleware.queue.consumer;

import ch.qos.logback.classic.Level;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.awspring.cloud.sqs.listener.SqsHeaders;
import io.awspring.cloud.sqs.listener.acknowledgement.Acknowledgement;
import it.pagopa.pn.commons.exceptions.PnInternalException;
import it.pagopa.pn.commons.utils.MDCUtils;
import it.pagopa.pn.ioconnector.config.PnIoConnectorConfig;
import it.pagopa.pn.ioconnector.middleware.db.IOConnectorRequestDao;
import it.pagopa.pn.ioconnector.middleware.db.entities.IOConnectorRequestEntity;
import it.pagopa.pn.ioconnector.model.EventType;
import it.pagopa.pn.ioconnector.model.OutcomeSource;
import it.pagopa.pn.ioconnector.service.webhook.WebhookOutcomeProcessor;
import it.pagopa.pn.ioconnector.springbootcfg.SpringAnalyzerActivation;
import it.pagopa.pn.ioconnector.utils.LogEventCaptor;
import it.pagopa.pn.ioconnector.utils.MdcTestSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.ChangeMessageVisibilityRequest;
import software.amazon.awssdk.services.sqs.model.GetQueueUrlRequest;
import software.amazon.awssdk.services.sqs.model.GetQueueUrlResponse;
import software.amazon.awssdk.services.sqs.model.SqsException;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WebhookEventWorkerTest {

    private static final String IO_MESSAGE_ID = "01JC7ZQ3M0IOMSG";
    private static final String OCCURRED_AT = "2026-12-01T10:15:30+01:00";
    private static final String TAX_ID = "RSSMRA80A01H501U";
    private static final String QUEUE_URL = "https://sqs/webhook-events-queue";

    @Mock private IOConnectorRequestDao dao;
    @Mock private WebhookOutcomeProcessor webhookOutcomeProcessor;
    @Mock private SqsClient sqsClient;
    @Mock private PnIoConnectorConfig config;
    @Mock private Acknowledgement acknowledgement;
    @Mock private SpringAnalyzerActivation springAnalyzerActivation;
    @Spy private ObjectMapper objectMapper = new ObjectMapper();

    @InjectMocks private WebhookEventWorker worker;

    private IOConnectorRequestEntity request(OutcomeSource source) {
        return IOConnectorRequestEntity.builder()
                .requestId("REQ-001")
                .ioMessageId(IO_MESSAGE_ID)
                .xPagopaIoConCxId("pn-delivery-push")
                .outcomeSource(source == null ? null : source.name())
                .build();
    }

    private Message<String> message(String body, int receiveCount) {
        return MessageBuilder.withPayload(body)
                .setHeader("Sqs_ReceiptHandle", "receipt-1")
                .setHeader(SqsHeaders.MessageSystemAttributes.SQS_APPROXIMATE_RECEIVE_COUNT,
                        String.valueOf(receiveCount))
                .build();
    }

    private String body(String eventType) {
        return "{\"serviceId\":\"SVC-001\",\"event\":{\"eventId\":\"EVT-001\",\"eventType\":\"" + eventType
                + "\",\"occurredAt\":\"" + OCCURRED_AT + "\",\"serviceId\":\"SVC-001\",\"message\":{\"messageId\":\""
                + IO_MESSAGE_ID + "\"}}}";
    }

    private Message<String> message(String eventType) {
        return message(body(eventType), 1);
    }

    private void stubWebhookRequest() {
        when(dao.findByIoMessageId(IO_MESSAGE_ID)).thenReturn(Optional.of(request(OutcomeSource.WEBHOOK)));
    }

    private void stubQueueUrlAndPolicy() {
        lenient().when(config.getSqsWebhookEventsQueueName()).thenReturn("pn-io-connector-webhook-events-queue");
        lenient().when(sqsClient.getQueueUrl(any(GetQueueUrlRequest.class)))
                .thenReturn(GetQueueUrlResponse.builder().queueUrl(QUEUE_URL).build());
        lenient().when(config.getWebhookEventRetryPolicy()).thenReturn(List.of(10, 30, 60, 120));
    }

    private int capturedVisibility() {
        ArgumentCaptor<ChangeMessageVisibilityRequest> captor =
                ArgumentCaptor.forClass(ChangeMessageVisibilityRequest.class);
        verify(sqsClient).changeMessageVisibility(captor.capture());
        assertThat(captor.getValue().receiptHandle()).isEqualTo("receipt-1");
        return captor.getValue().visibilityTimeout();
    }

    private void verifyNotCorrelatedHandling(Message<String> message, int expectedDelay) {
        worker.process(message, acknowledgement);

        assertThat(capturedVisibility()).isEqualTo(expectedDelay);
        verify(acknowledgement, never()).acknowledge();
        verifyNoInteractions(webhookOutcomeProcessor);
    }

    @ParameterizedTest
    @CsvSource({
            "message.status.processed,DELIVERED_TO_USER",
            "message.status.failed,IO_DELIVERY_FAILED",
            "message.status.rejected,IO_DELIVERY_FAILED",
            "message.read.true,'DELIVERED_TO_USER,READ'"
    })
    void process_acquiringEventType_passesMappedTypesAndOccurredAtThenAcknowledges(String eventType, String expected) {
        stubWebhookRequest();
        Message<String> message = message(eventType);

        worker.process(message, acknowledgement);

        List<EventType> types = Arrays.stream(expected.split(",")).map(EventType::valueOf).toList();
        verify(webhookOutcomeProcessor).process(any(IOConnectorRequestEntity.class), eq(types),
                eq(Instant.parse("2026-12-01T09:15:30Z")));
        verify(acknowledgement).acknowledge();
        verify(sqsClient, never()).changeMessageVisibility(any(ChangeMessageVisibilityRequest.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"message.status.accepted", "message.status.throttled", "message.read.false",
            "message.test", "message.something.new"})
    void process_eventTypeWithoutTypesToAcquire_acknowledgesWithoutAnyDynamoAccess(String eventType) {
        worker.process(message(eventType), acknowledgement);

        verify(acknowledgement).acknowledge();
        verifyNoInteractions(dao, webhookOutcomeProcessor);
        verify(sqsClient, never()).changeMessageVisibility(any(ChangeMessageVisibilityRequest.class));
    }

    @ParameterizedTest
    @CsvSource({
            "message.status.accepted,NO_MESSAGE",
            "message.status.throttled,NO_OCCURRED_AT",
            "message.read.false,NO_MESSAGE",
            "message.read.false,NO_OCCURRED_AT",
            "message.test,NO_MESSAGE",
            "message.test,NO_OCCURRED_AT",
            "message.something.new,NO_MESSAGE",
            "message.something.new,NO_OCCURRED_AT"
    })
    void process_eventTypeWithoutTypesToAcquireAndIncompleteData_acknowledgesWithoutEffects(String eventType, String missing) {
        String event = "NO_MESSAGE".equals(missing)
                ? "{\"eventId\":\"E\",\"eventType\":\"" + eventType + "\",\"occurredAt\":\"" + OCCURRED_AT + "\"}"
                : "{\"eventId\":\"E\",\"eventType\":\"" + eventType + "\",\"message\":{\"messageId\":\""
                        + IO_MESSAGE_ID + "\"}}";

        worker.process(message("{\"serviceId\":\"SVC-001\",\"event\":" + event + "}", 1), acknowledgement);

        verify(acknowledgement).acknowledge();
        verifyNoInteractions(dao, webhookOutcomeProcessor);
        verify(sqsClient, never()).changeMessageVisibility(any(ChangeMessageVisibilityRequest.class));
    }

    @Test
    void process_throttled_logsAndAcknowledges() {
        try (LogEventCaptor logs = LogEventCaptor.attachToAllApplicationLoggers()) {
            worker.process(message("message.status.throttled"), acknowledgement);

            assertThat(logs.anyMessageContains("throttled")).isTrue();
        }
        verify(acknowledgement).acknowledge();
    }

    @Test
    void process_unknownFieldsInEventAndMessage_areIgnored() {
        stubWebhookRequest();
        String body = "{\"serviceId\":\"SVC-001\",\"extra\":{\"a\":1},\"event\":{\"eventId\":\"EVT-001\","
                + "\"eventType\":\"message.status.processed\",\"occurredAt\":\"" + OCCURRED_AT + "\","
                + "\"message\":{\"messageId\":\"" + IO_MESSAGE_ID + "\",\"isRead\":false,\"newInner\":{\"z\":1}},"
                + "\"newField\":[1,2],\"nested\":{\"x\":\"y\"}}}";

        worker.process(message(body, 1), acknowledgement);

        verify(webhookOutcomeProcessor).process(any(IOConnectorRequestEntity.class),
                eq(List.of(EventType.DELIVERED_TO_USER)), any(Instant.class));
        verify(acknowledgement).acknowledge();
    }

    private static final String SPEC_PROCESSED = """
            {"eventId":"9c5e62a9-4d94-4f67-92fc-9bb7de4f2010","eventType":"message.status.processed",
            "occurredAt":"2026-10-15T09:15:00.000Z","serviceId":"01M750R4WTFCV3TBM7Q8ZENRWC",
            "message":{"messageId":"01ARZ3NDEKTSV4RRFFQ69G5FAV","status":"PROCESSED"}}""";
    private static final String SPEC_READ_TRUE = """
            {"eventId":"107ea2ab-8289-4d76-bf33-a8c79d26a3e3","eventType":"message.read.true",
            "occurredAt":"2026-10-15T09:17:30.000Z","serviceId":"01M750R4WTFCV3TBM7Q8ZENRWC",
            "message":{"messageId":"01ARZ3NDEKTSV4RRFFQ69G5FAV","isRead":true}}""";

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "SPEC_PROCESSED|DELIVERED_TO_USER|2026-10-15T09:15:00Z",
            "SPEC_READ_TRUE|'DELIVERED_TO_USER,READ'|2026-10-15T09:17:30Z"
    })
    void process_specSamplePayload_isCorrelatedByMessageIdAndProcessed(String sample, String expected, String occurredAt) {
        String event = "SPEC_PROCESSED".equals(sample) ? SPEC_PROCESSED : SPEC_READ_TRUE;
        String body = "{\"serviceId\":\"01M750R4WTFCV3TBM7Q8ZENRWC\",\"event\":" + event + "}";
        IOConnectorRequestEntity entity = request(OutcomeSource.WEBHOOK);
        when(dao.findByIoMessageId("01ARZ3NDEKTSV4RRFFQ69G5FAV")).thenReturn(Optional.of(entity));

        worker.process(message(body, 1), acknowledgement);

        List<EventType> types = Arrays.stream(expected.split(",")).map(EventType::valueOf).toList();
        verify(webhookOutcomeProcessor).process(entity, types, Instant.parse(occurredAt));
        verify(acknowledgement).acknowledge();
    }

    @Test
    void process_outcomeSourceWebhook_processesWithRequestFromCorrelationThenAcknowledges() {
        IOConnectorRequestEntity entity = request(OutcomeSource.WEBHOOK);
        when(dao.findByIoMessageId(IO_MESSAGE_ID)).thenReturn(Optional.of(entity));

        worker.process(message("message.status.processed"), acknowledgement);

        verify(webhookOutcomeProcessor).process(entity, List.of(EventType.DELIVERED_TO_USER),
                Instant.parse("2026-12-01T09:15:30Z"));
        verify(acknowledgement).acknowledge();
    }

    @ParameterizedTest
    @CsvSource(value = {"POLLING,future", "POLLING,past", "NULL,future", "NULL,past"})
    void process_outcomeSourcePollingOrAbsent_acknowledgesIgnoringEvent(String source, String maxDate) {
        IOConnectorRequestEntity entity = request("NULL".equals(source) ? null : OutcomeSource.valueOf(source));
        entity.setPollingMaxDate("future".equals(maxDate)
                ? Instant.now().plusSeconds(86400).toString()
                : Instant.now().minusSeconds(86400).toString());
        when(dao.findByIoMessageId(IO_MESSAGE_ID)).thenReturn(Optional.of(entity));

        worker.process(message("message.read.true"), acknowledgement);

        verify(acknowledgement).acknowledge();
        verifyNoInteractions(webhookOutcomeProcessor);
        verify(dao, never()).acquireType(anyString(), any(), any(), anyBoolean());
        verify(dao, never()).raiseStatus(anyString(), any());
        verify(sqsClient, never()).changeMessageVisibility(any(ChangeMessageVisibilityRequest.class));
    }

    @Test
    void process_notCorrelatedEvent_recordsMetricOnceWithServiceIdOfQueueMessage() {
        stubQueueUrlAndPolicy();
        when(dao.findByIoMessageId(IO_MESSAGE_ID)).thenReturn(Optional.empty());

        worker.process(message("message.status.processed"), acknowledgement);

        verify(springAnalyzerActivation, times(1)).recordWebhookEventNotCorrelated("SVC-001");
        verifyNoMoreInteractions(springAnalyzerActivation);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 5})
    void process_notCorrelatedEventOnRedelivery_recordsMetricOncePerDelivery(int receiveCount) {
        stubQueueUrlAndPolicy();
        when(dao.findByIoMessageId(IO_MESSAGE_ID)).thenReturn(Optional.empty());

        worker.process(message(body("message.status.processed"), receiveCount), acknowledgement);

        verify(springAnalyzerActivation, times(1)).recordWebhookEventNotCorrelated("SVC-001");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ",\"serviceId\":\"\"", ",\"serviceId\":\"  \""})
    void process_notCorrelatedEventWithoutServiceId_recordsMetricWithUnconfiguredServiceId(String serviceIdField) {
        stubQueueUrlAndPolicy();
        when(dao.findByIoMessageId(IO_MESSAGE_ID)).thenReturn(Optional.empty());
        String body = "{\"event\":{\"eventId\":\"EVT-001\",\"eventType\":\"message.status.processed\","
                + "\"occurredAt\":\"" + OCCURRED_AT + "\",\"message\":{\"messageId\":\"" + IO_MESSAGE_ID + "\"}}"
                + serviceIdField + "}";

        worker.process(message(body, 1), acknowledgement);

        verify(springAnalyzerActivation, times(1))
                .recordWebhookEventNotCorrelated(SpringAnalyzerActivation.UNCONFIGURED_SERVICE_ID);
    }

    @ParameterizedTest
    @ValueSource(strings = {"message.status.processed", "message.read.true", "message.status.failed"})
    void process_correlatedWebhookEvent_doesNotRecordNotCorrelatedMetric(String eventType) {
        stubWebhookRequest();

        worker.process(message(eventType), acknowledgement);

        verify(springAnalyzerActivation, never()).recordWebhookEventNotCorrelated(anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"POLLING", "NULL"})
    void process_correlatedPollingEvent_doesNotRecordNotCorrelatedMetric(String source) {
        when(dao.findByIoMessageId(IO_MESSAGE_ID))
                .thenReturn(Optional.of(request("NULL".equals(source) ? null : OutcomeSource.valueOf(source))));

        worker.process(message("message.read.true"), acknowledgement);

        verify(springAnalyzerActivation, never()).recordWebhookEventNotCorrelated(anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"serviceId\":\"SVC-001\",\"event\":{\"eventId\":\"E\",\"eventType\":\"message.status.processed\",\"occurredAt\":\"2026-12-01T10:15:30+01:00\"}}",
            "{\"serviceId\":\"SVC-001\",\"event\":{\"eventId\":\"E\",\"eventType\":\"message.status.processed\",\"occurredAt\":\"2026-12-01T10:15:30+01:00\",\"message\":{\"messageId\":\"\"}}}",
            "{\"serviceId\":\"SVC-001\",\"event\":{\"eventId\":\"E\",\"eventType\":\"message.status.processed\",\"message\":{\"messageId\":\"01JC7ZQ3M0IOMSG\"}}}",
            "{\"serviceId\":\"SVC-001\",\"event\":{\"eventId\":\"E\",\"eventType\":\"message.status.processed\",\"occurredAt\":\"yesterday\",\"message\":{\"messageId\":\"01JC7ZQ3M0IOMSG\"}}}",
            "{\"serviceId\":\"SVC-001\"}",
            "not a json",
            ""
    })
    void process_invalidData_doesNotRecordNotCorrelatedMetric(String body) {
        stubQueueUrlAndPolicy();

        worker.process(message(body, 1), acknowledgement);

        verify(springAnalyzerActivation, never()).recordWebhookEventNotCorrelated(anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"message.status.throttled", "message.unknown.type"})
    void process_eventTypeWithoutEffects_doesNotRecordNotCorrelatedMetric(String eventType) {
        worker.process(message(eventType), acknowledgement);

        verify(springAnalyzerActivation, never()).recordWebhookEventNotCorrelated(anyString());
    }

    @ParameterizedTest
    @CsvSource({"1,10", "2,30", "3,60", "4,120", "5,120", "9,120"})
    void process_notCorrelatedEvent_doesNotAcknowledgeAndDelaysByPolicyIndexedByReceiveCount(int receiveCount, int delay) {
        stubQueueUrlAndPolicy();
        when(dao.findByIoMessageId(IO_MESSAGE_ID)).thenReturn(Optional.empty());

        verifyNotCorrelatedHandling(message(body("message.status.processed"), receiveCount), delay);
    }

    @Test
    void process_notCorrelatedEvent_usesQueueUrlOfWebhookEventsQueue() {
        stubQueueUrlAndPolicy();
        when(dao.findByIoMessageId(IO_MESSAGE_ID)).thenReturn(Optional.empty());

        worker.process(message("message.read.true"), acknowledgement);

        ArgumentCaptor<ChangeMessageVisibilityRequest> captor =
                ArgumentCaptor.forClass(ChangeMessageVisibilityRequest.class);
        verify(sqsClient).changeMessageVisibility(captor.capture());
        assertThat(captor.getValue().queueUrl()).isEqualTo(QUEUE_URL);
    }

    @Test
    void process_changeMessageVisibilityFails_propagatesWithoutAcknowledge() {
        stubQueueUrlAndPolicy();
        when(dao.findByIoMessageId(IO_MESSAGE_ID)).thenReturn(Optional.empty());
        when(sqsClient.changeMessageVisibility(any(ChangeMessageVisibilityRequest.class)))
                .thenThrow(SqsException.builder().message("invalid receipt handle").build());
        Message<String> message = message("message.status.processed");

        assertThatThrownBy(() -> worker.process(message, acknowledgement))
                .isInstanceOf(SqsException.class);

        verify(acknowledgement, never()).acknowledge();
    }

    @Test
    void process_notCorrelatedEvent_lastAttemptKeepsLastPolicyValue() {
        stubQueueUrlAndPolicy();
        when(dao.findByIoMessageId(IO_MESSAGE_ID)).thenReturn(Optional.empty());

        verifyNotCorrelatedHandling(message(body("message.status.processed"), 5), 120);
    }

    @Test
    void process_receiveCountHeaderMissing_treatedAsFirstDelivery() {
        stubQueueUrlAndPolicy();
        when(dao.findByIoMessageId(IO_MESSAGE_ID)).thenReturn(Optional.empty());
        Message<String> message = MessageBuilder.withPayload(body("message.status.processed"))
                .setHeader("Sqs_ReceiptHandle", "receipt-1")
                .build();

        verifyNotCorrelatedHandling(message, 10);
    }

    @Test
    void process_notCorrelatedEvent_logsWithoutPersonalData() {
        stubQueueUrlAndPolicy();
        when(dao.findByIoMessageId(IO_MESSAGE_ID)).thenReturn(Optional.empty());
        String body = "{\"serviceId\":\"SVC-001\",\"event\":{\"eventId\":\"EVT-001\","
                + "\"eventType\":\"message.status.processed\",\"occurredAt\":\"" + OCCURRED_AT + "\","
                + "\"message\":{\"messageId\":\"" + IO_MESSAGE_ID + "\",\"fiscalCode\":\"" + TAX_ID + "\"}}}";

        try (LogEventCaptor logs = LogEventCaptor.attachToAllApplicationLoggers()) {
            worker.process(message(body, 1), acknowledgement);

            assertThat(logs.events()).isNotEmpty();
            assertThat(logs.anyEventContains(TAX_ID)).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"serviceId\":\"SVC-001\",\"event\":{\"eventId\":\"E\",\"eventType\":\"message.status.processed\",\"message\":{\"messageId\":\"01JC7ZQ3M0IOMSG\"}}}",
            "{\"serviceId\":\"SVC-001\",\"event\":{\"eventId\":\"E\",\"eventType\":\"message.status.processed\",\"occurredAt\":\"yesterday\",\"message\":{\"messageId\":\"01JC7ZQ3M0IOMSG\"}}}",
            "{\"serviceId\":\"SVC-001\",\"event\":{\"eventId\":\"E\",\"eventType\":\"message.status.processed\",\"occurredAt\":\"2026-12-01T10:15:30\",\"message\":{\"messageId\":\"01JC7ZQ3M0IOMSG\"}}}",
            "{\"serviceId\":\"SVC-001\",\"event\":{\"eventId\":\"E\",\"eventType\":\"message.status.processed\",\"occurredAt\":\"2026-12-01T10:15:30+01:00\"}}",
            "{\"serviceId\":\"SVC-001\",\"event\":{\"eventId\":\"E\",\"eventType\":\"message.status.processed\",\"occurredAt\":\"2026-12-01T10:15:30+01:00\",\"message\":{}}}",
            "{\"serviceId\":\"SVC-001\",\"event\":{\"eventId\":\"E\",\"eventType\":\"message.status.processed\",\"occurredAt\":\"2026-12-01T10:15:30+01:00\",\"message\":{\"messageId\":\"\"}}}",
            "{\"serviceId\":\"SVC-001\",\"event\":{\"eventId\":\"E\",\"eventType\":\"message.status.processed\",\"occurredAt\":\"2026-12-01T10:15:30+01:00\",\"messageId\":\"01JC7ZQ3M0IOMSG\"}}",
            "{\"serviceId\":\"SVC-001\"}",
            "not a json",
            "{\"serviceId\":",
            ""
    })
    void process_dataError_isHandledAsNotCorrelated(String body) {
        stubQueueUrlAndPolicy();
        lenient().when(dao.findByIoMessageId(IO_MESSAGE_ID)).thenReturn(Optional.of(request(OutcomeSource.WEBHOOK)));

        verifyNotCorrelatedHandling(message(body, 2), 30);
        verify(dao, never()).acquireType(anyString(), any(), any(), anyBoolean());
    }

    @Test
    void process_payloadNotReadable_logsCauseWithoutBody() {
        stubQueueUrlAndPolicy();

        try (LogEventCaptor logs = LogEventCaptor.attachToAllApplicationLoggers()) {
            worker.process(message("{\"fiscalCode\":\"" + TAX_ID + "\",", 1), acknowledgement);

            assertThat(logs.hasEvent(Level.WARN, "payload not readable")).isTrue();
        }
    }

    @Test
    void process_messageIdMissing_logsCauseAndEventId() {
        stubQueueUrlAndPolicy();
        String body = "{\"serviceId\":\"SVC-001\",\"event\":{\"eventId\":\"EVT-LOG-1\","
                + "\"eventType\":\"message.status.processed\",\"occurredAt\":\"" + OCCURRED_AT + "\"}}";

        try (LogEventCaptor logs = LogEventCaptor.attachToAllApplicationLoggers()) {
            worker.process(message(body, 1), acknowledgement);

            assertThat(logs.hasEvent(Level.WARN, "messageId missing", "EVT-LOG-1")).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ",\"occurredAt\":\"yesterday\""})
    void process_occurredAtMissingOrInvalid_logsCauseAndEventId(String occurredAtField) {
        stubQueueUrlAndPolicy();
        String body = "{\"serviceId\":\"SVC-001\",\"event\":{\"eventId\":\"EVT-LOG-2\","
                + "\"eventType\":\"message.status.processed\",\"message\":{\"messageId\":\"" + IO_MESSAGE_ID
                + "\"}" + occurredAtField + "}}";

        try (LogEventCaptor logs = LogEventCaptor.attachToAllApplicationLoggers()) {
            worker.process(message(body, 1), acknowledgement);

            assertThat(logs.hasEvent(Level.WARN, "occurredAt missing or invalid", "EVT-LOG-2")).isTrue();
        }
    }

    @Test
    void process_invalidJsonBody_logsWithoutBodyContent() {
        stubQueueUrlAndPolicy();
        String body = "{\"fiscalCode\":\"" + TAX_ID + "\",";

        try (LogEventCaptor logs = LogEventCaptor.attachToAllApplicationLoggers()) {
            worker.process(message(body, 1), acknowledgement);

            assertThat(logs.events()).isNotEmpty();
            assertThat(logs.anyEventContains(TAX_ID)).isFalse();
        }
    }

    @Test
    void process_processorThrows_rethrowsWithoutAcknowledge() {
        stubWebhookRequest();
        doThrow(new PnInternalException("publish failed", "ERR"))
                .when(webhookOutcomeProcessor).process(any(IOConnectorRequestEntity.class), any(), any(Instant.class));
        Message<String> message = message("message.status.processed");

        assertThatThrownBy(() -> worker.process(message, acknowledgement))
                .isInstanceOf(PnInternalException.class);

        verify(acknowledgement, never()).acknowledge();
        verify(sqsClient, never()).changeMessageVisibility(any(ChangeMessageVisibilityRequest.class));
    }

    @Test
    void process_neverLogsTaxIdInClear() {
        stubWebhookRequest();
        String body = "{\"serviceId\":\"SVC-001\",\"event\":{\"eventId\":\"EVT-001\",\"eventType\":\"message.read.true\","
                + "\"occurredAt\":\"" + OCCURRED_AT + "\",\"message\":{\"messageId\":\"" + IO_MESSAGE_ID + "\","
                + "\"fiscalCode\":\"" + TAX_ID + "\"}}}";

        try (LogEventCaptor logs = LogEventCaptor.attachToAllApplicationLoggers()) {
            worker.process(message(body, 1), acknowledgement);

            assertThat(logs.events()).isNotEmpty();
            assertThat(logs.anyEventContains(TAX_ID)).isFalse();
        }
    }

    @Test
    void process_processorThrows_neverLogsTaxIdInClear() {
        stubWebhookRequest();
        doThrow(new IllegalStateException("failure for " + TAX_ID))
                .when(webhookOutcomeProcessor).process(any(IOConnectorRequestEntity.class), any(), any(Instant.class));
        Message<String> message = message(body("message.read.true"), 1);

        try (LogEventCaptor logs = LogEventCaptor.attachToAllApplicationLoggers()) {
            assertThatThrownBy(() -> worker.process(message, acknowledgement))
                    .isInstanceOf(IllegalStateException.class);

            assertThat(logs.anyEventContains(TAX_ID)).isFalse();
        }
    }

    private IOConnectorRequestEntity requestWithIun(OutcomeSource source) {
        IOConnectorRequestEntity entity = request(source);
        entity.setIun("IUN-001");
        entity.setRecipientTaxId(TAX_ID);
        return entity;
    }

    @Test
    void process_correlatedWebhookEvent_addsRequestIdAndIunToMdc() {
        when(dao.findByIoMessageId(IO_MESSAGE_ID)).thenReturn(Optional.of(requestWithIun(OutcomeSource.WEBHOOK)));
        AtomicReference<Map<String, String>> captured = new AtomicReference<>();
        doAnswer(invocation -> {
            captured.set(MdcTestSupport.snapshot());
            return null;
        }).when(webhookOutcomeProcessor).process(any(), any(), any());

        worker.process(message("message.status.processed"), acknowledgement);

        assertThat(captured.get())
                .containsEntry(MDCUtils.MDC_PN_CTX_REQUEST_ID, "REQ-001")
                .containsEntry(MDCUtils.MDC_PN_IUN_KEY, "IUN-001");
        assertThat(captured.get().values()).doesNotContain(TAX_ID);
        assertThat(MdcTestSupport.snapshot()).doesNotContainKey(MDCUtils.MDC_PN_CTX_REQUEST_ID);
    }

    @Test
    void process_correlatedPollingEvent_addsRequestIdToMdcBeforeIgnoring() {
        when(dao.findByIoMessageId(IO_MESSAGE_ID)).thenReturn(Optional.of(requestWithIun(OutcomeSource.POLLING)));
        AtomicReference<Map<String, String>> captured = new AtomicReference<>();
        doAnswer(invocation -> {
            captured.set(MdcTestSupport.snapshot());
            return null;
        }).when(acknowledgement).acknowledge();

        worker.process(message("message.status.processed"), acknowledgement);

        assertThat(captured.get())
                .containsEntry(MDCUtils.MDC_PN_CTX_REQUEST_ID, "REQ-001")
                .containsEntry(MDCUtils.MDC_PN_IUN_KEY, "IUN-001");
        verifyNoInteractions(webhookOutcomeProcessor);
    }
}
