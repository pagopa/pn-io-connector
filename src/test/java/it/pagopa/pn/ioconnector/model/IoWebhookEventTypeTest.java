package it.pagopa.pn.ioconnector.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class IoWebhookEventTypeTest {

    @Test
    void values_areTheSevenRecognizedEventTypes() {
        assertThat(Arrays.stream(IoWebhookEventType.values()).map(IoWebhookEventType::getValue))
                .containsExactlyInAnyOrder(
                        "message.status.accepted", "message.status.throttled", "message.status.processed",
                        "message.status.failed", "message.status.rejected", "message.read.true", "message.read.false");
    }

    @Test
    void fromValue_recognizedValue_returnsMatchingType() {
        assertThat(IoWebhookEventType.fromValue("message.read.true")).contains(IoWebhookEventType.MESSAGE_READ_TRUE);
        assertThat(IoWebhookEventType.fromValue("message.status.processed")).contains(IoWebhookEventType.MESSAGE_STATUS_PROCESSED);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"message.test", "message.something.new", "MESSAGE.READ.TRUE", " message.read.true"})
    void fromValue_notRecognizedValue_returnsEmpty(String value) {
        assertThat(IoWebhookEventType.fromValue(value)).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(IoWebhookEventType.class)
    void acquiredTypesOf_everyEnumValue_returnsExpectedMapping(IoWebhookEventType type) {
        List<EventType> expected = switch (type) {
            case MESSAGE_STATUS_PROCESSED -> List.of(EventType.DELIVERED_TO_USER);
            case MESSAGE_STATUS_FAILED, MESSAGE_STATUS_REJECTED -> List.of(EventType.IO_DELIVERY_FAILED);
            case MESSAGE_READ_TRUE -> List.of(EventType.DELIVERED_TO_USER, EventType.READ);
            case MESSAGE_STATUS_ACCEPTED, MESSAGE_STATUS_THROTTLED, MESSAGE_READ_FALSE -> List.of();
        };

        assertThat(IoWebhookEventType.acquiredTypesOf(type.getValue())).isEqualTo(expected);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"message.test", "message.something.new"})
    void acquiredTypesOf_nullOrUnknownValue_returnsEmptyList(String value) {
        assertThat(IoWebhookEventType.acquiredTypesOf(value)).isEmpty();
    }
}
