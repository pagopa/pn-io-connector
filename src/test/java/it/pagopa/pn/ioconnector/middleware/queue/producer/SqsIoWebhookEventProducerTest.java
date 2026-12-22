package it.pagopa.pn.ioconnector.middleware.queue.producer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.pagopa.pn.commons.exceptions.PnInternalException;
import it.pagopa.pn.commons.utils.MDCUtils;
import it.pagopa.pn.ioconnector.exceptions.PnIoConnectorExceptionCodes;
import it.pagopa.pn.ioconnector.utils.LogEventCaptor;
import it.pagopa.pn.ioconnector.utils.MdcTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.BatchResultErrorEntry;
import software.amazon.awssdk.services.sqs.model.GetQueueUrlRequest;
import software.amazon.awssdk.services.sqs.model.GetQueueUrlResponse;
import software.amazon.awssdk.services.sqs.model.MessageSystemAttributeNameForSends;
import software.amazon.awssdk.services.sqs.model.QueueDoesNotExistException;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequestEntry;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchResponse;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SqsIoWebhookEventProducerTest {

    private static final String QUEUE_NAME = "pn-io-connector-webhook-events-queue";
    private static final String QUEUE_URL = "http://localhost/000000000000/" + QUEUE_NAME;

    @Mock private SqsClient sqsClient;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private SqsIoWebhookEventProducer producer;

    @BeforeEach
    void setUp() {
        producer = new SqsIoWebhookEventProducer(sqsClient, QUEUE_NAME, objectMapper);
    }

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    private void stubQueueUrl() {
        when(sqsClient.getQueueUrl(any(GetQueueUrlRequest.class)))
                .thenReturn(GetQueueUrlResponse.builder().queueUrl(QUEUE_URL).build());
    }

    private void stubBatchSuccess() {
        when(sqsClient.sendMessageBatch(any(SendMessageBatchRequest.class)))
                .thenReturn(SendMessageBatchResponse.builder().build());
    }

    private JsonNode event(int index) throws Exception {
        return objectMapper.readTree("{\"eventType\":\"message.status.processed\",\"messageId\":\"M" + index
                + "\",\"newField\":{\"nested\":[1,2]}}");
    }

    private List<JsonNode> events(int count) throws Exception {
        List<JsonNode> events = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            events.add(event(i));
        }
        return events;
    }

    @Test
    void sendEvents_singleEvent_sendsServiceIdAndEventAsReceivedToConfiguredQueue() throws Exception {
        stubQueueUrl();
        stubBatchSuccess();

        producer.sendEvents("SVC-001", List.of(event(0)));

        ArgumentCaptor<GetQueueUrlRequest> urlRequest = ArgumentCaptor.forClass(GetQueueUrlRequest.class);
        ArgumentCaptor<SendMessageBatchRequest> batch = ArgumentCaptor.forClass(SendMessageBatchRequest.class);
        verify(sqsClient).getQueueUrl(urlRequest.capture());
        verify(sqsClient).sendMessageBatch(batch.capture());
        assertThat(urlRequest.getValue().queueName()).isEqualTo(QUEUE_NAME);
        assertThat(batch.getValue().queueUrl()).isEqualTo(QUEUE_URL);
        assertThat(batch.getValue().entries()).hasSize(1);
        JsonNode body = objectMapper.readTree(batch.getValue().entries().get(0).messageBody());
        assertThat(body.fieldNames()).toIterable().containsExactlyInAnyOrder("serviceId", "event");
        assertThat(body.get("serviceId").asText()).isEqualTo("SVC-001");
        assertThat(body.get("event")).isEqualTo(event(0));
    }

    @Test
    void sendEvents_nonAsciiEvent_preservesCharacters() throws Exception {
        stubQueueUrl();
        stubBatchSuccess();
        JsonNode event = objectMapper.readTree("{\"eventType\":\"message.status.rejected\",\"rejectionReason\":\"non è valido\"}");

        producer.sendEvents("SVC-001", List.of(event));

        ArgumentCaptor<SendMessageBatchRequest> batch = ArgumentCaptor.forClass(SendMessageBatchRequest.class);
        verify(sqsClient).sendMessageBatch(batch.capture());
        JsonNode body = objectMapper.readTree(batch.getValue().entries().get(0).messageBody());
        assertThat(body.get("event").get("rejectionReason").asText()).isEqualTo("non è valido");
    }

    @Test
    void sendEvents_manyEvents_sendsOneMessageEachInBatchesOfTenWithUniqueIds() throws Exception {
        stubQueueUrl();
        stubBatchSuccess();

        producer.sendEvents("SVC-001", events(25));

        ArgumentCaptor<SendMessageBatchRequest> batches = ArgumentCaptor.forClass(SendMessageBatchRequest.class);
        verify(sqsClient, times(3)).sendMessageBatch(batches.capture());
        assertThat(batches.getAllValues()).extracting(b -> b.entries().size()).containsExactly(10, 10, 5);
        List<SendMessageBatchRequestEntry> entries = batches.getAllValues().stream()
                .flatMap(b -> b.entries().stream()).toList();
        assertThat(entries).extracting(SendMessageBatchRequestEntry::id).doesNotHaveDuplicates();
        List<String> messageIds = new ArrayList<>();
        for (SendMessageBatchRequestEntry entry : entries) {
            messageIds.add(objectMapper.readTree(entry.messageBody()).get("event").get("messageId").asText());
        }
        assertThat(messageIds).hasSize(25).doesNotHaveDuplicates();
    }

    @Test
    void sendEvents_largeEvents_splitsBatchesWithinAggregatePayloadLimitPreservingOrder() throws Exception {
        stubQueueUrl();
        stubBatchSuccess();
        List<JsonNode> events = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            events.add(objectMapper.readTree("{\"eventType\":\"message.status.processed\",\"messageId\":\"M" + i
                    + "\",\"padding\":\"" + "x".repeat(120 * 1024) + "\"}"));
        }

        producer.sendEvents("SVC-001", events);

        ArgumentCaptor<SendMessageBatchRequest> batches = ArgumentCaptor.forClass(SendMessageBatchRequest.class);
        verify(sqsClient, times(2)).sendMessageBatch(batches.capture());
        assertThat(batches.getAllValues()).allSatisfy(b ->
                assertThat(b.entries().stream()
                        .mapToInt(e -> e.messageBody().getBytes(StandardCharsets.UTF_8).length).sum())
                        .isLessThanOrEqualTo(1024 * 1024));
        List<String> messageIds = new ArrayList<>();
        for (SendMessageBatchRequestEntry entry : batches.getAllValues().stream()
                .flatMap(b -> b.entries().stream()).toList()) {
            messageIds.add(objectMapper.readTree(entry.messageBody()).get("event").get("messageId").asText());
        }
        assertThat(messageIds).containsExactly("M0", "M1", "M2", "M3", "M4", "M5", "M6", "M7", "M8", "M9");
    }

    @Test
    void sendEvents_noEvents_doesNotCallSqs() {
        producer.sendEvents("SVC-001", List.of());

        verify(sqsClient, never()).sendMessageBatch(any(SendMessageBatchRequest.class));
    }

    @Test
    void sendEvents_batchWithFailedEntries_throwsPnInternalExceptionWithoutEventContent() throws Exception {
        stubQueueUrl();
        when(sqsClient.sendMessageBatch(any(SendMessageBatchRequest.class)))
                .thenReturn(SendMessageBatchResponse.builder()
                        .failed(BatchResultErrorEntry.builder().id("1").code("InternalError").senderFault(false).build())
                        .build());

        assertThatThrownBy(() -> producer.sendEvents("SVC-001", events(3)))
                .isInstanceOfSatisfying(PnInternalException.class, e -> {
                    assertThat(e.getProblem().getErrors().get(0).getCode())
                            .isEqualTo(PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_WEBHOOK_QUEUE_ERROR);
                    assertThat(e.getProblem().getDetail()).doesNotContain("newField").doesNotContain("M0");
                });
    }

    @Test
    void sendEvents_failureInSecondBatch_throwsPnInternalException() throws Exception {
        stubQueueUrl();
        when(sqsClient.sendMessageBatch(any(SendMessageBatchRequest.class)))
                .thenReturn(SendMessageBatchResponse.builder().build())
                .thenReturn(SendMessageBatchResponse.builder()
                        .failed(BatchResultErrorEntry.builder().id("3").code("InternalError").senderFault(false).build())
                        .build());

        assertThatThrownBy(() -> producer.sendEvents("SVC-001", events(15)))
                .isInstanceOf(PnInternalException.class);
    }

    @Test
    void sendEvents_sqsClientThrows_throwsPnInternalException() throws Exception {
        stubQueueUrl();
        when(sqsClient.sendMessageBatch(any(SendMessageBatchRequest.class)))
                .thenThrow(QueueDoesNotExistException.builder().message("missing").build());

        assertThatThrownBy(() -> producer.sendEvents("SVC-001", events(1)))
                .isInstanceOfSatisfying(PnInternalException.class, e ->
                        assertThat(e.getProblem().getErrors().get(0).getCode())
                                .isEqualTo(PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_WEBHOOK_QUEUE_ERROR));
    }

    @Test
    void sendEvents_queueUrlLookupFails_throwsPnInternalException() throws Exception {
        when(sqsClient.getQueueUrl(any(GetQueueUrlRequest.class)))
                .thenThrow(QueueDoesNotExistException.builder().message("missing").build());

        assertThatThrownBy(() -> producer.sendEvents("SVC-001", events(1)))
                .isInstanceOf(PnInternalException.class);
    }

    @Test
    void sendEvents_withTraceInMdc_setsAwsTraceHeaderOnEveryEntry() throws Exception {
        stubQueueUrl();
        stubBatchSuccess();
        MDC.put(MDCUtils.MDC_TRACE_ID_KEY, MdcTestSupport.XRAY_TRACE);

        producer.sendEvents("SVC-001", events(12));

        ArgumentCaptor<SendMessageBatchRequest> batches = ArgumentCaptor.forClass(SendMessageBatchRequest.class);
        verify(sqsClient, times(2)).sendMessageBatch(batches.capture());
        List<SendMessageBatchRequestEntry> entries = batches.getAllValues().stream()
                .flatMap(b -> b.entries().stream()).toList();
        assertThat(entries).hasSize(12).allSatisfy(entry ->
                assertThat(entry.messageSystemAttributes().get(MessageSystemAttributeNameForSends.AWS_TRACE_HEADER)
                        .stringValue()).isEqualTo(MdcTestSupport.XRAY_TRACE));
    }

    @Test
    void sendEvents_withoutTraceInMdc_doesNotSetSystemAttributes() throws Exception {
        stubQueueUrl();
        stubBatchSuccess();

        producer.sendEvents("SVC-001", events(1));

        ArgumentCaptor<SendMessageBatchRequest> batch = ArgumentCaptor.forClass(SendMessageBatchRequest.class);
        verify(sqsClient).sendMessageBatch(batch.capture());
        assertThat(batch.getValue().entries().get(0).hasMessageSystemAttributes()).isFalse();
    }

    @Test
    void sendEvents_calledTwice_resolvesQueueUrlOnce() throws Exception {
        stubQueueUrl();
        stubBatchSuccess();

        producer.sendEvents("SVC-001", events(1));
        producer.sendEvents("SVC-001", events(1));

        verify(sqsClient, times(1)).getQueueUrl(any(GetQueueUrlRequest.class));
        verify(sqsClient, times(2)).sendMessageBatch(any(SendMessageBatchRequest.class));
    }

    @Test
    void sendEvents_queueUrlLookupFailsThenSucceeds_retriesLookup() throws Exception {
        when(sqsClient.getQueueUrl(any(GetQueueUrlRequest.class)))
                .thenThrow(QueueDoesNotExistException.builder().message("missing").build())
                .thenReturn(GetQueueUrlResponse.builder().queueUrl(QUEUE_URL).build());
        stubBatchSuccess();

        assertThatThrownBy(() -> producer.sendEvents("SVC-001", events(1))).isInstanceOf(PnInternalException.class);
        producer.sendEvents("SVC-001", events(1));

        verify(sqsClient, times(1)).sendMessageBatch(any(SendMessageBatchRequest.class));
    }

    @Test
    void sendEvents_isolatedSurrogateAndAccents_writesAsciiOnlyBodyThatReadsBackIdentical() throws Exception {
        stubQueueUrl();
        stubBatchSuccess();
        JsonNode event = objectMapper.readTree(
                "{\"eventType\":\"message.status.rejected\",\"rejectionReason\":\"lone \\ud800 and \u00e8 and \u20ac\"}");

        producer.sendEvents("SVC-001", List.of(event));

        ArgumentCaptor<SendMessageBatchRequest> batch = ArgumentCaptor.forClass(SendMessageBatchRequest.class);
        verify(sqsClient).sendMessageBatch(batch.capture());
        String messageBody = batch.getValue().entries().get(0).messageBody();
        assertThat(messageBody.chars()).allMatch(c -> c < 128);
        assertThat(objectMapper.readTree(messageBody).get("event")).isEqualTo(event);
    }

    @Test
    void sendEvents_failure_doesNotLogInProducer() throws Exception {
        stubQueueUrl();
        when(sqsClient.sendMessageBatch(any(SendMessageBatchRequest.class)))
                .thenThrow(QueueDoesNotExistException.builder().message("missing").build());

        try (LogEventCaptor captor = LogEventCaptor.attachTo(SqsIoWebhookEventProducer.class)) {
            assertThatThrownBy(() -> producer.sendEvents("SVC-001", events(1))).isInstanceOf(PnInternalException.class);

            assertThat(captor.events()).isEmpty();
        }
    }
}
