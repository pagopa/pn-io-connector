package it.pagopa.pn.ioconnector.service.webhook;

import it.pagopa.pn.ioconnector.config.PnIoConnectorConfig;
import it.pagopa.pn.ioconnector.middleware.db.IOConnectorRequestDao;
import it.pagopa.pn.ioconnector.middleware.db.entities.IOConnectorRequestEntity;
import it.pagopa.pn.ioconnector.model.EventType;
import it.pagopa.pn.ioconnector.model.OutcomeEvent;
import it.pagopa.pn.ioconnector.service.eventbridge.EventBridgeProducer;
import lombok.CustomLog;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Optional;

@Component
@CustomLog
public class WebhookOutcomeProcessor {

    private final IOConnectorRequestDao dao;
    private final EventBridgeProducer eventBridgeProducer;
    private final PnIoConnectorConfig config;
    private final Clock clock;

    @Autowired
    public WebhookOutcomeProcessor(IOConnectorRequestDao dao, EventBridgeProducer eventBridgeProducer,
                                   PnIoConnectorConfig config) {
        this(dao, eventBridgeProducer, config, Clock.systemUTC());
    }

    public WebhookOutcomeProcessor(IOConnectorRequestDao dao, EventBridgeProducer eventBridgeProducer,
                                   PnIoConnectorConfig config, Clock clock) {
        this.dao = dao;
        this.eventBridgeProducer = eventBridgeProducer;
        this.config = config;
        this.clock = clock;
    }

    public void process(IOConnectorRequestEntity request, List<EventType> types, Instant occurredAt) {
        for (EventType type : types) {
            processType(request, type, occurredAt);
        }
    }

    private void processType(IOConnectorRequestEntity request, EventType type, Instant occurredAt) {
        String requestId = request.getRequestId();
        IOConnectorRequestEntity.Event event = IOConnectorRequestEntity.Event.builder()
                .eventDate(occurredAt.toString())
                .status(type.name())
                .acquiredAt(clock.instant().toString())
                .build();
        boolean acquired = dao.acquireType(requestId, type, event, type.isNotify());
        dao.raiseStatus(requestId, type);
        if (!type.isNotify()) {
            return;
        }
        Optional<Instant> publishTimestamp = acquired
                ? Optional.of(occurredAt)
                : pendingRepublishTimestamp(requestId, type, occurredAt);
        if (publishTimestamp.isPresent()) {
            eventBridgeProducer.publishOrThrow(buildOutcomeEvent(request, type, publishTimestamp.get()));
            dao.removePendingType(requestId, type);
            log.debug("Webhook outcome published requestId={} eventType={}", requestId, type);
        }
    }

    private Optional<Instant> pendingRepublishTimestamp(String requestId, EventType type, Instant occurredAt) {
        IOConnectorRequestEntity current = dao.findByIdConsistentRead(requestId).orElse(null);
        if (current == null || current.getPendingTypes() == null || !current.getPendingTypes().contains(type.name())) {
            return Optional.empty();
        }
        IOConnectorRequestEntity.Event acquired = acquiredElementOf(current, type).orElse(null);
        if (acquired == null) {
            return Optional.of(occurredAt);
        }
        return isStale(acquired) ? Optional.of(originalTimestamp(acquired).orElse(occurredAt)) : Optional.empty();
    }

    private Optional<IOConnectorRequestEntity.Event> acquiredElementOf(IOConnectorRequestEntity current, EventType type) {
        if (current.getEventList() == null) {
            return Optional.empty();
        }
        return current.getEventList().stream()
                .filter(element -> type.name().equals(element.getStatus()))
                .findFirst();
    }

    private boolean isStale(IOConnectorRequestEntity.Event element) {
        if (element.getAcquiredAt() == null) {
            return true;
        }
        try {
            Duration age = Duration.between(Instant.parse(element.getAcquiredAt()), clock.instant());
            return age.compareTo(Duration.ofSeconds(config.getWebhookPendingRepublishMinAgeSeconds())) > 0;
        } catch (DateTimeParseException e) {
            return true;
        }
    }

    private Optional<Instant> originalTimestamp(IOConnectorRequestEntity.Event element) {
        if (element.getEventDate() == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(Instant.parse(element.getEventDate()));
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }

    private OutcomeEvent buildOutcomeEvent(IOConnectorRequestEntity request, EventType type, Instant occurredAt) {
        return OutcomeEvent.builder()
                .requestId(request.getRequestId())
                .xPagopaIoConCxId(request.getXPagopaIoConCxId())
                .ioMessageId(request.getIoMessageId())
                .noticeCode(request.getPaymentData() != null ? request.getPaymentData().getNoticeCode() : null)
                .eventType(type)
                .eventTimestamp(occurredAt)
                .build();
    }
}
