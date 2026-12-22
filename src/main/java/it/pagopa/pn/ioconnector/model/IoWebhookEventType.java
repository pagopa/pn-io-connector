package it.pagopa.pn.ioconnector.model;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

@Getter
@RequiredArgsConstructor
public enum IoWebhookEventType {

    MESSAGE_STATUS_ACCEPTED("message.status.accepted"),
    MESSAGE_STATUS_THROTTLED("message.status.throttled"),
    MESSAGE_STATUS_PROCESSED("message.status.processed"),
    MESSAGE_STATUS_FAILED("message.status.failed"),
    MESSAGE_STATUS_REJECTED("message.status.rejected"),
    MESSAGE_READ_TRUE("message.read.true"),
    MESSAGE_READ_FALSE("message.read.false");

    private final String value;

    public static Optional<IoWebhookEventType> fromValue(String value) {
        return Arrays.stream(values()).filter(type -> type.value.equals(value)).findFirst();
    }

    public static List<EventType> acquiredTypesOf(String value) {
        return fromValue(value).map(IoWebhookEventType::acquiredTypes).orElse(List.of());
    }

    private List<EventType> acquiredTypes() {
        return switch (this) {
            case MESSAGE_STATUS_PROCESSED -> List.of(EventType.DELIVERED_TO_USER);
            case MESSAGE_STATUS_FAILED, MESSAGE_STATUS_REJECTED -> List.of(EventType.IO_DELIVERY_FAILED);
            case MESSAGE_READ_TRUE -> List.of(EventType.DELIVERED_TO_USER, EventType.READ);
            case MESSAGE_STATUS_ACCEPTED, MESSAGE_STATUS_THROTTLED, MESSAGE_READ_FALSE -> List.of();
        };
    }
}
