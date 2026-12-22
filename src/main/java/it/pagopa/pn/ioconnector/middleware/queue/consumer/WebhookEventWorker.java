package it.pagopa.pn.ioconnector.middleware.queue.consumer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.awspring.cloud.sqs.annotation.SqsListener;
import io.awspring.cloud.sqs.listener.SqsHeaders;
import io.awspring.cloud.sqs.listener.acknowledgement.Acknowledgement;
import it.pagopa.pn.commons.utils.MDCUtils;
import it.pagopa.pn.ioconnector.config.PnIoConnectorConfig;
import it.pagopa.pn.ioconnector.middleware.db.IOConnectorRequestDao;
import it.pagopa.pn.ioconnector.middleware.db.entities.IOConnectorRequestEntity;
import it.pagopa.pn.ioconnector.model.EventType;
import it.pagopa.pn.ioconnector.model.IoWebhookEvent;
import it.pagopa.pn.ioconnector.model.IoWebhookEventType;
import it.pagopa.pn.ioconnector.model.IoWebhookQueueMessage;
import it.pagopa.pn.ioconnector.model.OutcomeSource;
import it.pagopa.pn.ioconnector.service.webhook.WebhookOutcomeProcessor;
import it.pagopa.pn.ioconnector.springbootcfg.SpringAnalyzerActivation;
import it.pagopa.pn.ioconnector.utils.IoConnectorMDCUtils;
import it.pagopa.pn.ioconnector.utils.LogUtils;
import lombok.CustomLog;
import lombok.RequiredArgsConstructor;
import org.springframework.messaging.Message;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.ChangeMessageVisibilityRequest;
import software.amazon.awssdk.services.sqs.model.GetQueueUrlRequest;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;

import static it.pagopa.pn.ioconnector.utils.LogUtils.WEBHOOK_EVENT_WORKER_PROCESS;

@Component
@CustomLog
@RequiredArgsConstructor
public class WebhookEventWorker {

    private static final String RECEIPT_HANDLE_HEADER = "Sqs_ReceiptHandle";

    private final IOConnectorRequestDao dao;
    private final WebhookOutcomeProcessor webhookOutcomeProcessor;
    private final SqsClient sqsClient;
    private final PnIoConnectorConfig config;
    private final ObjectMapper objectMapper;
    private final SpringAnalyzerActivation springAnalyzerActivation;

    @SqsListener(value = "${pn.io-connector.sqs-webhook-events-queue-name}")
    public void process(Message<String> message, Acknowledgement acknowledgement) {
        UUID messageId = message.getHeaders().getId();
        IoWebhookQueueMessage queueMessage = parseQueueMessage(message.getPayload());
        IoWebhookEvent event = queueMessage != null ? queueMessage.getEvent() : null;
        IoConnectorMDCUtils.initContext(
                message.getHeaders().get(SqsHeaders.MessageSystemAttributes.SQS_AWS_TRACE_HEADER, String.class),
                messageId != null ? messageId.toString() : null,
                null,
                null,
                null,
                event != null ? event.getMessageId() : null);
        log.logStartingProcess(WEBHOOK_EVENT_WORKER_PROCESS);
        try {
            handleMessage(message, event, queueMessage != null ? queueMessage.getServiceId() : null, acknowledgement);
        } catch (RuntimeException e) {
            log.logEndingProcess(WEBHOOK_EVENT_WORKER_PROCESS, false, LogUtils.describeError(e), null);
            throw e;
        } finally {
            IoConnectorMDCUtils.clear();
        }
    }

    private void handleMessage(Message<String> message, IoWebhookEvent event, String serviceId, Acknowledgement acknowledgement) {
        if (event == null) {
            rejectInvalidData(message, "payload not readable", null);
            return;
        }

        List<EventType> types = IoWebhookEventType.acquiredTypesOf(event.getEventType());
        if (types.isEmpty()) {
            if (IoWebhookEventType.MESSAGE_STATUS_THROTTLED.getValue().equals(event.getEventType())) {
                log.info("Webhook event throttled received, nothing to acquire");
            }
            acknowledgement.acknowledge();
            log.logEndingProcess(WEBHOOK_EVENT_WORKER_PROCESS);
            return;
        }

        if (!StringUtils.hasText(event.getMessageId())) {
            rejectInvalidData(message, "messageId missing", event.getEventId());
            return;
        }
        Instant occurredAt = parseOccurredAt(event.getOccurredAt());
        if (occurredAt == null) {
            rejectInvalidData(message, "occurredAt missing or invalid", event.getEventId());
            return;
        }

        IOConnectorRequestEntity request = dao.findByIoMessageId(event.getMessageId()).orElse(null);
        if (request == null) {
            log.warn("Webhook event not correlated to any request, message not acknowledged");
            springAnalyzerActivation.recordWebhookEventNotCorrelated(
                    StringUtils.hasText(serviceId) ? serviceId : SpringAnalyzerActivation.UNCONFIGURED_SERVICE_ID);
            delayRedelivery(message);
            log.logEndingProcess(WEBHOOK_EVENT_WORKER_PROCESS, false, "event not correlated", null);
            return;
        }
        IoConnectorMDCUtils.addToContext(MDCUtils.MDC_PN_CTX_REQUEST_ID, request.getRequestId());
        IoConnectorMDCUtils.addToContext(MDCUtils.MDC_PN_IUN_KEY, request.getIun());

        if (request.effectiveOutcomeSource() != OutcomeSource.WEBHOOK) {
            log.info("Webhook event ignored, outcome source is not webhook");
            acknowledgement.acknowledge();
            log.logEndingProcess(WEBHOOK_EVENT_WORKER_PROCESS);
            return;
        }

        webhookOutcomeProcessor.process(request, types, occurredAt);
        acknowledgement.acknowledge();
        log.logEndingProcess(WEBHOOK_EVENT_WORKER_PROCESS);
    }

    private void rejectInvalidData(Message<String> message, String cause, String eventId) {
        log.warn("Webhook event with invalid data: {} eventId={}, message not acknowledged", cause, eventId);
        delayRedelivery(message);
        log.logEndingProcess(WEBHOOK_EVENT_WORKER_PROCESS, false, "invalid event data: " + cause, null);
    }

    private IoWebhookQueueMessage parseQueueMessage(String body) {
        if (!StringUtils.hasText(body)) {
            return null;
        }
        try {
            return objectMapper.readValue(body, IoWebhookQueueMessage.class);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private Instant parseOccurredAt(String occurredAt) {
        if (!StringUtils.hasText(occurredAt)) {
            return null;
        }
        try {
            return OffsetDateTime.parse(occurredAt).toInstant();
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private void delayRedelivery(Message<String> message) {
        List<Integer> policy = config.getWebhookEventRetryPolicy();
        int index = Math.min(receiveCount(message), policy.size()) - 1;
        String queueUrl = sqsClient.getQueueUrl(GetQueueUrlRequest.builder()
                .queueName(config.getSqsWebhookEventsQueueName())
                .build()).queueUrl();
        sqsClient.changeMessageVisibility(ChangeMessageVisibilityRequest.builder()
                .queueUrl(queueUrl)
                .receiptHandle(message.getHeaders().get(RECEIPT_HANDLE_HEADER, String.class))
                .visibilityTimeout(policy.get(index))
                .build());
    }

    private int receiveCount(Message<String> message) {
        String value = message.getHeaders().get(
                SqsHeaders.MessageSystemAttributes.SQS_APPROXIMATE_RECEIVE_COUNT, String.class);
        try {
            return value == null ? 1 : Math.max(1, Integer.parseInt(value));
        } catch (NumberFormatException e) {
            return 1;
        }
    }
}
