package it.pagopa.pn.ioconnector.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.pagopa.pn.ioconnector.config.IoServiceConfigurationResolver;
import it.pagopa.pn.ioconnector.config.IoWebhookServiceState;
import it.pagopa.pn.ioconnector.generated.openapi.server.v1.api.IoWebhookApi;
import it.pagopa.pn.ioconnector.middleware.queue.producer.SqsIoWebhookEventProducer;
import it.pagopa.pn.ioconnector.model.IoWebhookEventType;
import it.pagopa.pn.ioconnector.service.webhook.IoWebhookSignatureVerifier;
import it.pagopa.pn.ioconnector.springbootcfg.SpringAnalyzerActivation;
import lombok.CustomLog;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

@CustomLog
@RestController
@RequiredArgsConstructor
public class IoWebhookController implements IoWebhookApi {

    private final IoServiceConfigurationResolver ioServiceConfigurationResolver;
    private final IoWebhookSignatureVerifier signatureVerifier;
    private final SqsIoWebhookEventProducer webhookEventProducer;
    private final ObjectMapper objectMapper;
    private final SpringAnalyzerActivation springAnalyzerActivation;

    @Override
    public ResponseEntity<Void> receiveIoWebhookEvents(String serviceId, byte[] body, String webhookId,
                                                       String webhookTimestamp, String webhookSignature) {
        ResponseEntity<Void> rejection = checkServiceState(serviceId, webhookId);
        if (rejection == null) {
            rejection = checkAuthenticity(serviceId, body, webhookId, webhookTimestamp, webhookSignature);
        }
        if (rejection != null) {
            return rejection;
        }

        JsonNode root = parseArray(serviceId, webhookId, body);
        if (root == null) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        }
        List<JsonNode> accepted = new ArrayList<>();
        for (JsonNode event : root) {
            if (!event.isObject()) {
                log.warn("Webhook for serviceId {} webhookId {} rejected: array element is not an object", serviceId, webhookId);
                return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
            }
            if (isAccepted(serviceId, webhookId, event)) {
                accepted.add(event);
            }
        }
        log.info("Webhook for serviceId {} webhookId {}: received {} events, forwarding {}",
                serviceId, webhookId, root.size(), accepted.size());
        return writeEvents(serviceId, webhookId, accepted);
    }

    private ResponseEntity<Void> checkServiceState(String serviceId, String webhookId) {
        IoWebhookServiceState state = ioServiceConfigurationResolver.getWebhookState(serviceId);
        if (state == IoWebhookServiceState.NOT_CONFIGURED) {
            String metricServiceId = ioServiceConfigurationResolver.isServiceConfigured(serviceId)
                    ? serviceId : SpringAnalyzerActivation.UNCONFIGURED_SERVICE_ID;
            springAnalyzerActivation.recordWebhookCallReceived(metricServiceId);
            springAnalyzerActivation.recordWebhookSignatureRejected(metricServiceId);
            log.warn("Webhook for serviceId {} webhookId {} rejected: service not configured", serviceId, webhookId);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        springAnalyzerActivation.recordWebhookCallReceived(serviceId);
        if (state == IoWebhookServiceState.MISCONFIGURED) {
            log.warn("Webhook for serviceId {} webhookId {} rejected: service misconfigured", serviceId, webhookId);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        return null;
    }

    private ResponseEntity<Void> checkAuthenticity(String serviceId, byte[] body, String webhookId,
                                                   String webhookTimestamp, String webhookSignature) {
        if (!StringUtils.hasText(webhookId) || !StringUtils.hasText(webhookTimestamp)
                || !StringUtils.hasText(webhookSignature) || body == null) {
            log.warn("Webhook for serviceId {} webhookId {} rejected: missing headers or body", serviceId, webhookId);
            springAnalyzerActivation.recordWebhookSignatureRejected(serviceId);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        if (!signatureVerifier.isTimestampWithinTolerance(webhookTimestamp)) {
            log.warn("Webhook for serviceId {} webhookId {} rejected: timestamp out of tolerance", serviceId, webhookId);
            springAnalyzerActivation.recordWebhookSignatureRejected(serviceId);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        List<String> secrets = ioServiceConfigurationResolver.getWebhookSecrets(serviceId);
        if (!signatureVerifier.isSignatureValid(webhookId, webhookTimestamp, body, webhookSignature, secrets)) {
            log.warn("Webhook for serviceId {} webhookId {} rejected: invalid signature", serviceId, webhookId);
            springAnalyzerActivation.recordWebhookSignatureRejected(serviceId);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        return null;
    }

    private JsonNode parseArray(String serviceId, String webhookId, byte[] body) {
        JsonNode root;
        try {
            root = objectMapper.readTree(body);
        } catch (IOException e) {
            log.warn("Webhook for serviceId {} webhookId {} rejected: body is not valid JSON", serviceId, webhookId);
            return null;
        }
        if (root == null || !root.isArray()) {
            log.warn("Webhook for serviceId {} webhookId {} rejected: body is not an array", serviceId, webhookId);
            return null;
        }
        return root;
    }

    private boolean isAccepted(String serviceId, String webhookId, JsonNode event) {
        String eventId = event.path("eventId").isTextual() ? event.get("eventId").asText() : null;
        String eventType = event.path("eventType").isTextual() ? event.get("eventType").asText() : null;
        if (IoWebhookEventType.fromValue(eventType).isEmpty()) {
            log.info("Webhook event {} discarded for serviceId {} webhookId {}: eventType not recognized or test",
                    eventId, serviceId, webhookId);
            return false;
        }
        if (!event.path("serviceId").isTextual() || !serviceId.equals(event.get("serviceId").asText())) {
            log.warn("Webhook event {} discarded for serviceId {} webhookId {}: serviceId in body differs from path",
                    eventId, serviceId, webhookId);
            return false;
        }
        return true;
    }

    private ResponseEntity<Void> writeEvents(String serviceId, String webhookId, List<JsonNode> accepted) {
        if (!accepted.isEmpty()) {
            try {
                webhookEventProducer.sendEvents(serviceId, accepted);
            } catch (RuntimeException e) {
                log.error("Error writing webhook events for serviceId {} webhookId {}", serviceId, webhookId, e);
                return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
            }
        }
        return ResponseEntity.noContent().build();
    }
}
