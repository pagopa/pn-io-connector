package it.pagopa.pn.ioconnector.middleware.queue.producer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.pagopa.pn.commons.exceptions.PnInternalException;
import it.pagopa.pn.ioconnector.exceptions.PnIoConnectorExceptionCodes;
import it.pagopa.pn.ioconnector.utils.IoConnectorMDCUtils;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.GetQueueUrlRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequestEntry;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchResponse;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

public class SqsIoWebhookEventProducer {

    private static final int MAX_BATCH_SIZE = 10;
    private static final int MAX_BATCH_PAYLOAD_BYTES = 1024 * 1024;

    private final SqsClient sqsClient;
    private final String queueName;
    private final ObjectMapper objectMapper;
    private final ObjectWriter asciiWriter;
    private final ReentrantLock queueUrlLock = new ReentrantLock();
    private volatile String queueUrl;

    public SqsIoWebhookEventProducer(SqsClient sqsClient, String queueName, ObjectMapper objectMapper) {
        this.sqsClient = sqsClient;
        this.queueName = queueName;
        this.objectMapper = objectMapper;
        this.asciiWriter = objectMapper.writer().with(JsonWriteFeature.ESCAPE_NON_ASCII);
    }

    public void sendEvents(String serviceId, List<JsonNode> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        try {
            List<String> bodies = new ArrayList<>();
            for (JsonNode event : events) {
                bodies.add(serialize(serviceId, event));
            }
            String url = resolveQueueUrl();
            int from = 0;
            int payloadBytes = 0;
            for (int i = 0; i < bodies.size(); i++) {
                int bodyBytes = bodies.get(i).getBytes(StandardCharsets.UTF_8).length;
                if (i > from && (i - from == MAX_BATCH_SIZE || payloadBytes + bodyBytes > MAX_BATCH_PAYLOAD_BYTES)) {
                    sendBatch(url, bodies, from, i);
                    from = i;
                    payloadBytes = 0;
                }
                payloadBytes += bodyBytes;
            }
            sendBatch(url, bodies, from, bodies.size());
        } catch (PnInternalException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new PnInternalException("Error writing webhook events to queue",
                    PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_WEBHOOK_QUEUE_ERROR, e);
        }
    }

    private String resolveQueueUrl() {
        String url = queueUrl;
        if (url == null) {
            queueUrlLock.lock();
            try {
                url = queueUrl;
                if (url == null) {
                    url = sqsClient.getQueueUrl(GetQueueUrlRequest.builder().queueName(queueName).build()).queueUrl();
                    queueUrl = url;
                }
            } finally {
                queueUrlLock.unlock();
            }
        }
        return url;
    }

    private String serialize(String serviceId, JsonNode event) {
        ObjectNode message = objectMapper.createObjectNode();
        message.put("serviceId", serviceId);
        message.set("event", event);
        try {
            return asciiWriter.writeValueAsString(message);
        } catch (JsonProcessingException e) {
            throw new PnInternalException("Failed to serialize webhook event",
                    PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_WEBHOOK_QUEUE_ERROR, e);
        }
    }

    private void sendBatch(String url, List<String> bodies, int from, int to) {
        List<SendMessageBatchRequestEntry> entries = new ArrayList<>();
        for (int i = from; i < to; i++) {
            entries.add(IoConnectorMDCUtils.withAwsTraceHeader(SendMessageBatchRequestEntry.builder()
                    .id(String.valueOf(i))
                    .messageBody(bodies.get(i)))
                    .build());
        }
        SendMessageBatchResponse response = sqsClient.sendMessageBatch(
                SendMessageBatchRequest.builder().queueUrl(url).entries(entries).build());
        if (response.hasFailed() && !response.failed().isEmpty()) {
            throw new PnInternalException("Failed to write " + response.failed().size() + " of " + entries.size()
                    + " webhook events to queue " + queueName,
                    PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_WEBHOOK_QUEUE_ERROR);
        }
    }
}
