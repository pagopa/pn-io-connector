package it.pagopa.pn.ioconnector.middleware.queue.consumer;

import io.awspring.cloud.sqs.listener.SqsHeaders;
import io.awspring.cloud.sqs.listener.acknowledgement.Acknowledgement;
import it.pagopa.pn.ioconnector.config.PnIoConnectorConfig;
import it.pagopa.pn.ioconnector.localstack.LocalStackTestConfig;
import it.pagopa.pn.ioconnector.middleware.db.IOConnectorRequestDao;
import it.pagopa.pn.ioconnector.middleware.db.entities.IOConnectorRequestEntity;
import it.pagopa.pn.ioconnector.model.EventType;
import it.pagopa.pn.ioconnector.model.OutcomeEvent;
import it.pagopa.pn.ioconnector.model.OutcomeSource;
import it.pagopa.pn.ioconnector.service.eventbridge.EventBridgeProducer;
import it.pagopa.pn.ioconnector.springbootcfg.SpringAnalyzerActivation;
import it.pagopa.pn.ioconnector.utils.LogEventCaptor;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.MessageSystemAttributeName;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@SpringBootTest
@Import(LocalStackTestConfig.class)
class WebhookEventWorkerIntegrationTest {

    private static final String OCCURRED_AT = "2026-12-01T10:15:30+01:00";
    private static final String TAX_ID = "RSSMRA80A01H501U";

    @Autowired private WebhookEventWorker worker;
    @Autowired private IOConnectorRequestDao dao;
    @Autowired private SqsClient sqsClient;
    @Autowired private PnIoConnectorConfig config;
    @Autowired private MeterRegistry meterRegistry;

    @MockitoBean private EventBridgeProducer eventBridgeProducer;

    private final Acknowledgement acknowledgement = mock(Acknowledgement.class);

    private final List<String> receivedReceiptHandles = new ArrayList<>();

    private String queueUrl;

    @BeforeEach
    void setup() {
        reset(eventBridgeProducer, acknowledgement);
        queueUrl = sqsClient.getQueueUrl(r -> r.queueName(config.getSqsWebhookEventsQueueName())).queueUrl();
        sqsClient.purgeQueue(r -> r.queueUrl(queueUrl));
    }

    @AfterEach
    void deleteReceivedMessages() {
        receivedReceiptHandles.forEach(receiptHandle ->
                sqsClient.deleteMessage(r -> r.queueUrl(queueUrl).receiptHandle(receiptHandle)));
    }

    private IOConnectorRequestEntity saved(String requestId, OutcomeSource source) {
        IOConnectorRequestEntity entity = IOConnectorRequestEntity.builder()
                .requestId(requestId)
                .iun("IUN-001")
                .xPagopaIoConCxId("pn-delivery-push")
                .ioMessageId("IO-MSG-" + requestId)
                .status("SENT_TO_IO")
                .outcomeSource(source == null ? null : source.name())
                .createdAt(Instant.now().toString())
                .updatedAt(Instant.now().toString())
                .build();
        dao.save(entity);
        return entity;
    }

    private String body(String requestId, String eventType, String occurredAt) {
        return "{\"serviceId\":\"SVC-001\",\"event\":{\"eventId\":\"EVT-" + requestId + "\",\"eventType\":\""
                + eventType + "\",\"occurredAt\":\"" + occurredAt + "\",\"message\":{\"messageId\":\"IO-MSG-"
                + requestId + "\"}}}";
    }

    private Message<String> message(String body, String receiveCount) {
        return MessageBuilder.withPayload(body)
                .setHeader("Sqs_ReceiptHandle", "receipt")
                .setHeader(SqsHeaders.MessageSystemAttributes.SQS_APPROXIMATE_RECEIVE_COUNT, receiveCount)
                .build();
    }

    private Message<String> receivedFromQueue(String body, int visibilityTimeoutSeconds) {
        sqsClient.sendMessage(r -> r.queueUrl(queueUrl).messageBody(body));
        ReceiveMessageResponse received = sqsClient.receiveMessage(r -> r
                .queueUrl(queueUrl)
                .maxNumberOfMessages(1)
                .visibilityTimeout(visibilityTimeoutSeconds)
                .attributeNamesWithStrings("All")
                .waitTimeSeconds(5));
        assertThat(received.messages()).hasSize(1);
        String receiveCount = received.messages().get(0).attributes()
                .get(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT);
        receivedReceiptHandles.add(received.messages().get(0).receiptHandle());
        return MessageBuilder.withPayload(body)
                .setHeader("Sqs_ReceiptHandle", received.messages().get(0).receiptHandle())
                .setHeader(SqsHeaders.MessageSystemAttributes.SQS_APPROXIMATE_RECEIVE_COUNT, receiveCount)
                .build();
    }

    private void deliver(String requestId, String eventType, String occurredAt) {
        worker.process(message(body(requestId, eventType, occurredAt), "1"), acknowledgement);
    }

    private List<EventType> publishedTypes() {
        ArgumentCaptor<OutcomeEvent> captor = ArgumentCaptor.forClass(OutcomeEvent.class);
        verify(eventBridgeProducer, atLeast(0)).publishOrThrow(captor.capture());
        return captor.getAllValues().stream().map(OutcomeEvent::getEventType).toList();
    }

    @Test
    void readFlapAfterRead_readTrueReadFalseReadTrue_publishesReadOnceAndKeepsStatusRead() {
        saved("REQ-WK-FLAP-001", OutcomeSource.WEBHOOK);

        deliver("REQ-WK-FLAP-001", "message.read.true", OCCURRED_AT);
        deliver("REQ-WK-FLAP-001", "message.read.false", "2026-12-01T10:16:30+01:00");
        deliver("REQ-WK-FLAP-001", "message.read.true", "2026-12-01T10:17:30+01:00");

        IOConnectorRequestEntity fromDb = dao.findByIdConsistentRead("REQ-WK-FLAP-001").orElseThrow();
        assertThat(fromDb.getStatus()).isEqualTo("READ");
        assertThat(fromDb.getReachedTypes()).containsExactlyInAnyOrder("DELIVERED_TO_USER", "READ");
        assertThat(fromDb.getPendingTypes()).isNull();
        assertThat(publishedTypes()).containsExactly(EventType.DELIVERED_TO_USER, EventType.READ);
        verify(acknowledgement, times(3)).acknowledge();
    }

    @Test
    void duplicateRedelivery_idempotent_sameMessageTwiceDoesNotDuplicateOutcomes() {
        saved("REQ-WK-DUP-001", OutcomeSource.WEBHOOK);
        String body = body("REQ-WK-DUP-001", "message.read.true", OCCURRED_AT);

        worker.process(message(body, "1"), acknowledgement);
        worker.process(message(body, "1"), acknowledgement);

        IOConnectorRequestEntity fromDb = dao.findByIdConsistentRead("REQ-WK-DUP-001").orElseThrow();
        assertThat(fromDb.getEventList()).extracting(IOConnectorRequestEntity.Event::getStatus)
                .containsExactly("DELIVERED_TO_USER", "READ");
        assertThat(fromDb.getPendingTypes()).isNull();
        assertThat(publishedTypes()).containsExactly(EventType.DELIVERED_TO_USER, EventType.READ);
        verify(acknowledgement, times(2)).acknowledge();
    }

    @Test
    void singlePoll_multiState_readTrueOnRecordWithoutDeliveredRecordsBothTypesInOrder() {
        saved("REQ-WK-MULTI-001", OutcomeSource.WEBHOOK);

        deliver("REQ-WK-MULTI-001", "message.read.true", OCCURRED_AT);

        IOConnectorRequestEntity fromDb = dao.findByIdConsistentRead("REQ-WK-MULTI-001").orElseThrow();
        assertThat(fromDb.getEventList()).extracting(IOConnectorRequestEntity.Event::getStatus)
                .containsExactly("DELIVERED_TO_USER", "READ");
        assertThat(fromDb.getEventList()).extracting(IOConnectorRequestEntity.Event::getEventDate)
                .containsOnly("2026-12-01T09:15:30Z");
        assertThat(fromDb.getStatus()).isEqualTo("READ");
        assertThat(fromDb.getStatusRank()).isEqualTo(EventType.READ.getProgressionRank());
        assertThat(publishedTypes()).containsExactly(EventType.DELIVERED_TO_USER, EventType.READ);
        verify(acknowledgement).acknowledge();
    }

    @Test
    void failed_terminal_failedAfterRead_statusFailedWithoutFailureNotification() {
        saved("REQ-WK-FAILED-001", OutcomeSource.WEBHOOK);

        deliver("REQ-WK-FAILED-001", "message.read.true", OCCURRED_AT);
        deliver("REQ-WK-FAILED-001", "message.status.failed", "2026-12-01T10:20:30+01:00");

        IOConnectorRequestEntity fromDb = dao.findByIdConsistentRead("REQ-WK-FAILED-001").orElseThrow();
        assertThat(fromDb.getStatus()).isEqualTo("IO_DELIVERY_FAILED");
        assertThat(fromDb.getReachedTypes()).contains("IO_DELIVERY_FAILED");
        assertThat(publishedTypes()).doesNotContain(EventType.IO_DELIVERY_FAILED);
        verify(acknowledgement, times(2)).acknowledge();
    }

    @Test
    void failed_terminal_readAfterFailed_statusStaysFailedWithoutFailureNotification() {
        saved("REQ-WK-FAILED-002", OutcomeSource.WEBHOOK);

        deliver("REQ-WK-FAILED-002", "message.status.rejected", OCCURRED_AT);
        deliver("REQ-WK-FAILED-002", "message.read.true", "2026-12-01T10:20:30+01:00");

        IOConnectorRequestEntity fromDb = dao.findByIdConsistentRead("REQ-WK-FAILED-002").orElseThrow();
        assertThat(fromDb.getStatus()).isEqualTo("IO_DELIVERY_FAILED");
        assertThat(fromDb.getStatusRank()).isEqualTo(EventType.IO_DELIVERY_FAILED.getProgressionRank());
        assertThat(publishedTypes()).doesNotContain(EventType.IO_DELIVERY_FAILED);
        verify(acknowledgement, times(2)).acknowledge();
    }

    @Test
    void process_eventBeforeIoMessageIdSaved_notAcknowledgedThenProcessedWhenCorrelable() {
        String requestId = "REQ-WK-LATE-001";
        worker.process(receivedFromQueue(body(requestId, "message.status.processed", OCCURRED_AT), 60),
                acknowledgement);
        verify(acknowledgement, never()).acknowledge();
        verify(eventBridgeProducer, never()).publishOrThrow(any());

        saved(requestId, OutcomeSource.WEBHOOK);
        worker.process(message(body(requestId, "message.status.processed", OCCURRED_AT), "2"), acknowledgement);

        verify(acknowledgement).acknowledge();
        assertThat(publishedTypes()).containsExactly(EventType.DELIVERED_TO_USER);
        assertThat(dao.findByIdConsistentRead(requestId).orElseThrow().getStatus()).isEqualTo("DELIVERED_TO_USER");
    }

    @Test
    void process_outcomeSourcePollingOrAbsent_acknowledgedWithoutWritesNorPublications() {
        saved("REQ-WK-POLL-001", OutcomeSource.POLLING);
        saved("REQ-WK-POLL-002", null);

        deliver("REQ-WK-POLL-001", "message.read.true", OCCURRED_AT);
        deliver("REQ-WK-POLL-002", "message.status.failed", OCCURRED_AT);

        for (String requestId : List.of("REQ-WK-POLL-001", "REQ-WK-POLL-002")) {
            IOConnectorRequestEntity fromDb = dao.findByIdConsistentRead(requestId).orElseThrow();
            assertThat(fromDb.getStatus()).isEqualTo("SENT_TO_IO");
            assertThat(fromDb.getReachedTypes()).isNullOrEmpty();
            assertThat(fromDb.getEventList()).isNullOrEmpty();
        }
        verify(eventBridgeProducer, never()).publishOrThrow(any());
        verify(acknowledgement, times(2)).acknowledge();
    }

    @Test
    void process_notCorrelatedEvent_realSqsMessageStaysInFlightForPolicyDelay() throws InterruptedException {
        String body = body("REQ-WK-NOTFOUND-001", "message.status.processed", OCCURRED_AT);
        Message<String> message = receivedFromQueue(body, 5);
        assertThat(message.getHeaders().get(SqsHeaders.MessageSystemAttributes.SQS_APPROXIMATE_RECEIVE_COUNT,
                String.class)).isEqualTo("1");

        worker.process(message, acknowledgement);

        verify(acknowledgement, never()).acknowledge();
        Thread.sleep(7000);
        ReceiveMessageResponse again = sqsClient.receiveMessage(r -> r
                .queueUrl(queueUrl)
                .maxNumberOfMessages(10)
                .waitTimeSeconds(1));
        assertThat(again.messages()).extracting(m -> m.body())
                .doesNotContain(body);
    }

    @Test
    void process_notCorrelatedEvent_incrementsNotCorrelatedCounterForServiceId() {
        double before = notCorrelatedCount("SVC-001");

        worker.process(receivedFromQueue(body("REQ-WK-METRIC-001", "message.status.processed", OCCURRED_AT), 60), acknowledgement);

        assertThat(notCorrelatedCount("SVC-001")).isEqualTo(before + 1);
    }

    private double notCorrelatedCount(String serviceId) {
        Counter counter = meterRegistry
                .find(SpringAnalyzerActivation.IO_WEBHOOK_EVENTS_NOT_CORRELATED)
                .tag(SpringAnalyzerActivation.SERVICE_ID_DIMENSION, serviceId)
                .counter();
        return counter == null ? 0.0 : counter.count();
    }

    @Test
    void process_dataErrorBody_notAcknowledgedAndLogsWithoutPersonalData() {
        String body = "{\"fiscalCode\":\"" + TAX_ID + "\",";

        try (LogEventCaptor logs = LogEventCaptor.attachToAllApplicationLoggers()) {
            worker.process(receivedFromQueue(body, 60), acknowledgement);

            assertThat(logs.events()).isNotEmpty();
            assertThat(logs.anyEventContains(TAX_ID)).isFalse();
        }
        verify(acknowledgement, never()).acknowledge();
    }
}
