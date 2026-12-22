package it.pagopa.pn.ioconnector.service.eventbridge;

import ch.qos.logback.classic.Level;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import it.pagopa.pn.commons.exceptions.PnInternalException;
import it.pagopa.pn.ioconnector.config.PnIoConnectorConfig;
import it.pagopa.pn.ioconnector.model.EventType;
import it.pagopa.pn.ioconnector.model.OutcomeEvent;
import it.pagopa.pn.ioconnector.utils.LogEventCaptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.PutEventsRequest;
import software.amazon.awssdk.services.eventbridge.model.PutEventsResponse;
import software.amazon.awssdk.services.eventbridge.model.PutEventsResultEntry;

import java.time.Instant;

import static it.pagopa.pn.ioconnector.exceptions.PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_EVENTBRIDGE_PUBLISH_ERROR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class EventBridgeProducerTest {

    @Mock private EventBridgeClient eventBridgeClient;
    @Mock private PnIoConnectorConfig config;
    @Spy  private ObjectMapper objectMapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @InjectMocks private EventBridgeProducer eventBridgeProducer;

    @Test
    void publish_invokesEventBridgeWithCorrectParams() {
        when(config.getEventBridgeBusName()).thenReturn("pn-io-connector-bus");
        when(eventBridgeClient.putEvents(any(PutEventsRequest.class)))
                .thenReturn(PutEventsResponse.builder().failedEntryCount(0).build());

        OutcomeEvent event = OutcomeEvent.builder()
                .requestId("REQ-001")
                .xPagopaIoConCxId("pn-delivery-push")
                .ioMessageId("IO-MSG-001")
                .eventType(EventType.SENT_TO_IO)
                .build();

        eventBridgeProducer.publish(event);

        ArgumentCaptor<PutEventsRequest> captor = ArgumentCaptor.forClass(PutEventsRequest.class);
        verify(eventBridgeClient).putEvents(captor.capture());

        PutEventsRequest request = captor.getValue();
        assertThat(request.entries()).hasSize(1);
        String detail = request.entries().get(0).detail();
        assertThat(detail).contains("REQ-001");
        assertThat(detail).contains("SENT_TO_IO");
        assertThat(request.entries().get(0).eventBusName()).isEqualTo("pn-io-connector-bus");
        assertThat(request.entries().get(0).detailType()).isEqualTo("IoConnectorOutcomeEvent");
    }

    @Test
    void publish_serializesErrorDetail() {
        when(config.getEventBridgeBusName()).thenReturn("pn-io-connector-bus");
        when(eventBridgeClient.putEvents(any(PutEventsRequest.class)))
                .thenReturn(PutEventsResponse.builder().failedEntryCount(0).build());

        OutcomeEvent event = OutcomeEvent.builder()
                .requestId("REQ-002")
                .xPagopaIoConCxId("pn-delivery-push")
                .eventType(EventType.FAILED_TO_SEND)
                .errorDetail("404 - Not Found")
                .build();

        eventBridgeProducer.publish(event);

        ArgumentCaptor<PutEventsRequest> captor = ArgumentCaptor.forClass(PutEventsRequest.class);
        verify(eventBridgeClient).putEvents(captor.capture());

        String detail = captor.getValue().entries().get(0).detail();
        assertThat(detail).contains("FAILED_TO_SEND");
        assertThat(detail).contains("\"errorDetail\":\"404 - Not Found\"");
    }

    @Test
    void publish_logsIoMessageId() {
        when(config.getEventBridgeBusName()).thenReturn("pn-io-connector-bus");
        when(eventBridgeClient.putEvents(any(PutEventsRequest.class)))
                .thenReturn(PutEventsResponse.builder().failedEntryCount(0).build());

        try (LogEventCaptor logs = LogEventCaptor.attachTo(EventBridgeProducer.class)) {
            eventBridgeProducer.publish(OutcomeEvent.builder()
                    .requestId("REQ-001")
                    .ioMessageId("IO-MSG-001")
                    .eventType(EventType.SENT_TO_IO)
                    .build());

            assertThat(logs.anyMessageContains("IO-MSG-001")).isTrue();
        }
    }

    @Test
    void publish_successfulResponse_logsPublishedAndNoError() {
        when(config.getEventBridgeBusName()).thenReturn("pn-io-connector-bus");
        when(eventBridgeClient.putEvents(any(PutEventsRequest.class)))
                .thenReturn(PutEventsResponse.builder()
                        .failedEntryCount(0)
                        .entries(PutEventsResultEntry.builder().eventId("evt-1").build())
                        .build());

        try (LogEventCaptor logs = LogEventCaptor.attachTo(EventBridgeProducer.class)) {
            eventBridgeProducer.publish(OutcomeEvent.builder()
                    .requestId("REQ-001")
                    .eventType(EventType.SENT_TO_IO)
                    .build());

            assertThat(logs.hasEvent(Level.INFO, "Published to EventBridge", "evt-1")).isTrue();
            assertThat(logs.events()).noneMatch(e -> e.getLevel() == Level.ERROR);
        }
    }

    @Test
    void publish_failedEntry_logsErrorAndNoPublishedInfo() {
        when(config.getEventBridgeBusName()).thenReturn("pn-io-connector-bus");
        when(eventBridgeClient.putEvents(any(PutEventsRequest.class)))
                .thenReturn(PutEventsResponse.builder()
                        .failedEntryCount(1)
                        .entries(PutEventsResultEntry.builder()
                                .errorCode("InternalFailure")
                                .errorMessage("The request processing has failed")
                                .build())
                        .build());

        try (LogEventCaptor logs = LogEventCaptor.attachTo(EventBridgeProducer.class)) {
            eventBridgeProducer.publish(OutcomeEvent.builder()
                    .requestId("REQ-001")
                    .eventType(EventType.SENT_TO_IO)
                    .build());

            assertThat(logs.hasEvent(Level.ERROR, "Failed to publish to EventBridge",
                    "errorCode=InternalFailure", "errorMessage=The request processing has failed",
                    "requestId=REQ-001", "eventType=SENT_TO_IO")).isTrue();
            assertThat(logs.anyMessageContains("Published to EventBridge")).isFalse();
        }
    }

    @Test
    void publish_entryWithErrorCodeAndZeroFailedCount_logsErrorAndNoPublishedInfo() {
        when(config.getEventBridgeBusName()).thenReturn("pn-io-connector-bus");
        when(eventBridgeClient.putEvents(any(PutEventsRequest.class)))
                .thenReturn(PutEventsResponse.builder()
                        .failedEntryCount(0)
                        .entries(PutEventsResultEntry.builder()
                                .errorCode("ThrottlingException")
                                .errorMessage("Rate exceeded")
                                .build())
                        .build());

        try (LogEventCaptor logs = LogEventCaptor.attachTo(EventBridgeProducer.class)) {
            eventBridgeProducer.publish(OutcomeEvent.builder()
                    .requestId("REQ-001")
                    .eventType(EventType.SENT_TO_IO)
                    .build());

            assertThat(logs.hasEvent(Level.ERROR, "Failed to publish to EventBridge",
                    "errorCode=ThrottlingException", "errorMessage=Rate exceeded")).isTrue();
            assertThat(logs.anyMessageContains("Published to EventBridge")).isFalse();
        }
    }

    @Test
    void publishOrThrow_successfulResponse_publishesEntryWithCorrectParams() {
        when(config.getEventBridgeBusName()).thenReturn("pn-io-connector-bus");
        when(eventBridgeClient.putEvents(any(PutEventsRequest.class)))
                .thenReturn(PutEventsResponse.builder()
                        .failedEntryCount(0)
                        .entries(PutEventsResultEntry.builder().eventId("evt-1").build())
                        .build());

        eventBridgeProducer.publishOrThrow(OutcomeEvent.builder()
                .requestId("REQ-010")
                .xPagopaIoConCxId("pn-delivery-push")
                .ioMessageId("IO-MSG-010")
                .eventType(EventType.READ)
                .eventTimestamp(Instant.parse("2026-12-01T10:00:00Z"))
                .build());

        ArgumentCaptor<PutEventsRequest> captor = ArgumentCaptor.forClass(PutEventsRequest.class);
        verify(eventBridgeClient).putEvents(captor.capture());
        assertThat(captor.getValue().entries()).hasSize(1);
        assertThat(captor.getValue().entries().get(0).detail()).contains("REQ-010").contains("READ");
        assertThat(captor.getValue().entries().get(0).eventBusName()).isEqualTo("pn-io-connector-bus");
        assertThat(captor.getValue().entries().get(0).time()).isEqualTo(Instant.parse("2026-12-01T10:00:00Z"));
    }

    @Test
    void publishOrThrow_failedEntryCount_throwsPnInternalException() {
        when(config.getEventBridgeBusName()).thenReturn("pn-io-connector-bus");
        when(eventBridgeClient.putEvents(any(PutEventsRequest.class)))
                .thenReturn(PutEventsResponse.builder()
                        .failedEntryCount(1)
                        .entries(PutEventsResultEntry.builder()
                                .errorCode("InternalFailure")
                                .errorMessage("The request processing has failed")
                                .build())
                        .build());

        OutcomeEvent event = OutcomeEvent.builder().requestId("REQ-011").eventType(EventType.READ).build();

        assertThatThrownBy(() -> eventBridgeProducer.publishOrThrow(event))
                .isInstanceOf(PnInternalException.class)
                .satisfies(e -> {
                    PnInternalException ex = (PnInternalException) e;
                    assertThat(ex.getProblem().getErrors().get(0).getCode())
                            .isEqualTo(ERROR_CODE_IOCONNECTOR_EVENTBRIDGE_PUBLISH_ERROR);
                    assertThat(ex.getProblem().getDetail()).isEqualTo("Failed to publish to EventBridge errorCode=InternalFailure");
                });
    }

    @Test
    void publishOrThrow_failedEntryCountWithoutEntries_throwsPnInternalException() {
        when(config.getEventBridgeBusName()).thenReturn("pn-io-connector-bus");
        when(eventBridgeClient.putEvents(any(PutEventsRequest.class)))
                .thenReturn(PutEventsResponse.builder().failedEntryCount(1).build());

        OutcomeEvent event = OutcomeEvent.builder().requestId("REQ-012").eventType(EventType.READ).build();

        assertThatThrownBy(() -> eventBridgeProducer.publishOrThrow(event))
                .isInstanceOf(PnInternalException.class)
                .satisfies(e -> {
                    PnInternalException ex = (PnInternalException) e;
                    assertThat(ex.getProblem().getErrors().get(0).getCode())
                            .isEqualTo(ERROR_CODE_IOCONNECTOR_EVENTBRIDGE_PUBLISH_ERROR);
                    assertThat(ex.getProblem().getDetail()).isEqualTo("Failed to publish to EventBridge errorCode=null");
                });
    }

    @Test
    void publishOrThrow_entryWithErrorCodeAndZeroFailedCount_throwsPnInternalException() {
        when(config.getEventBridgeBusName()).thenReturn("pn-io-connector-bus");
        when(eventBridgeClient.putEvents(any(PutEventsRequest.class)))
                .thenReturn(PutEventsResponse.builder()
                        .failedEntryCount(0)
                        .entries(PutEventsResultEntry.builder()
                                .errorCode("ThrottlingException")
                                .errorMessage("Rate exceeded")
                                .build())
                        .build());

        OutcomeEvent event = OutcomeEvent.builder().requestId("REQ-013").eventType(EventType.READ).build();

        assertThatThrownBy(() -> eventBridgeProducer.publishOrThrow(event))
                .isInstanceOf(PnInternalException.class)
                .satisfies(e -> {
                    PnInternalException ex = (PnInternalException) e;
                    assertThat(ex.getProblem().getErrors().get(0).getCode())
                            .isEqualTo(ERROR_CODE_IOCONNECTOR_EVENTBRIDGE_PUBLISH_ERROR);
                    assertThat(ex.getProblem().getDetail()).isEqualTo("Failed to publish to EventBridge errorCode=ThrottlingException");
                });
    }

    @Test
    void publishOrThrow_clientThrows_propagatesException() {
        when(config.getEventBridgeBusName()).thenReturn("pn-io-connector-bus");
        when(eventBridgeClient.putEvents(any(PutEventsRequest.class)))
                .thenThrow(new IllegalStateException("boom"));

        OutcomeEvent event = OutcomeEvent.builder().requestId("REQ-014").eventType(EventType.READ).build();

        assertThatThrownBy(() -> eventBridgeProducer.publishOrThrow(event))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void publish_failedEntry_stillDoesNotThrow() {
        when(config.getEventBridgeBusName()).thenReturn("pn-io-connector-bus");
        when(eventBridgeClient.putEvents(any(PutEventsRequest.class)))
                .thenReturn(PutEventsResponse.builder().failedEntryCount(1).build());

        eventBridgeProducer.publish(OutcomeEvent.builder().requestId("REQ-015").eventType(EventType.READ).build());

        verify(eventBridgeClient).putEvents(any(PutEventsRequest.class));
    }
}
