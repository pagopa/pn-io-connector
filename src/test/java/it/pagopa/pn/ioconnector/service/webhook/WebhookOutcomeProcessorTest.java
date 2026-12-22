package it.pagopa.pn.ioconnector.service.webhook;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import it.pagopa.pn.commons.exceptions.PnInternalException;
import it.pagopa.pn.ioconnector.config.PnIoConnectorConfig;
import it.pagopa.pn.ioconnector.middleware.db.IOConnectorRequestDao;
import it.pagopa.pn.ioconnector.middleware.db.entities.IOConnectorRequestEntity;
import it.pagopa.pn.ioconnector.model.EventType;
import it.pagopa.pn.ioconnector.model.OutcomeEvent;
import it.pagopa.pn.ioconnector.service.eventbridge.EventBridgeProducer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.PutEventsRequest;
import software.amazon.awssdk.services.eventbridge.model.PutEventsResponse;
import software.amazon.awssdk.services.eventbridge.model.PutEventsResultEntry;

import java.time.Clock;
import java.time.ZoneOffset;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WebhookOutcomeProcessorTest {

    private static final String REQUEST_ID = "REQ-WH-001";
    private static final Instant OCCURRED_AT = Instant.parse("2026-12-01T10:15:30Z");

    @Mock private IOConnectorRequestDao dao;
    @Mock private EventBridgeProducer eventBridgeProducer;

    private static final Instant NOW = Instant.parse("2026-12-01T12:00:00Z");
    private static final int MIN_AGE_SECONDS = 30;

    private WebhookOutcomeProcessor processor;
    private PnIoConnectorConfig config;

    @BeforeEach
    void setUp() {
        config = new PnIoConnectorConfig();
        config.setWebhookPendingRepublishMinAgeSeconds(MIN_AGE_SECONDS);
        processor = new WebhookOutcomeProcessor(dao, eventBridgeProducer, config, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private IOConnectorRequestEntity pendingRequest(EventType type, Instant acquiredAt) {
        IOConnectorRequestEntity current = buildRequest();
        current.setPendingTypes(Set.of(type.name()));
        current.setEventList(List.of(IOConnectorRequestEntity.Event.builder()
                .status(type.name())
                .eventDate(OCCURRED_AT.toString())
                .acquiredAt(acquiredAt == null ? null : acquiredAt.toString())
                .build()));
        return current;
    }

    private Instant acquiredSecondsAgo(long seconds) {
        return NOW.minusSeconds(seconds);
    }

    private IOConnectorRequestEntity buildRequest() {
        return IOConnectorRequestEntity.builder()
                .requestId(REQUEST_ID)
                .xPagopaIoConCxId("pn-delivery-push")
                .ioMessageId("IO-MSG-001")
                .paymentData(IOConnectorRequestEntity.PaymentData.builder().noticeCode("NOTICE-001").build())
                .build();
    }

    private void acquireReturns(EventType type, boolean result) {
        when(dao.acquireType(eq(REQUEST_ID), eq(type), any(IOConnectorRequestEntity.Event.class), any(Boolean.class)))
                .thenReturn(result);
    }

    @Test
    void process_notifyTypeAcquired_acquiresRaisesPublishesAndRemovesPendingInOrder() {
        acquireReturns(EventType.DELIVERED_TO_USER, true);

        processor.process(buildRequest(), List.of(EventType.DELIVERED_TO_USER), OCCURRED_AT);

        InOrder order = inOrder(dao, eventBridgeProducer);
        order.verify(dao).acquireType(eq(REQUEST_ID), eq(EventType.DELIVERED_TO_USER),
                any(IOConnectorRequestEntity.Event.class), eq(true));
        order.verify(dao).raiseStatus(REQUEST_ID, EventType.DELIVERED_TO_USER);
        order.verify(eventBridgeProducer).publishOrThrow(any(OutcomeEvent.class));
        order.verify(dao).removePendingType(REQUEST_ID, EventType.DELIVERED_TO_USER);
        order.verifyNoMoreInteractions();
    }

    @Test
    void process_notifyTypeAcquired_eventListElementUsesTypeAndOccurredAt() {
        acquireReturns(EventType.DELIVERED_TO_USER, true);

        processor.process(buildRequest(), List.of(EventType.DELIVERED_TO_USER), OCCURRED_AT);

        ArgumentCaptor<IOConnectorRequestEntity.Event> captor =
                ArgumentCaptor.forClass(IOConnectorRequestEntity.Event.class);
        verify(dao).acquireType(eq(REQUEST_ID), eq(EventType.DELIVERED_TO_USER), captor.capture(), eq(true));
        assertThat(captor.getValue().getStatus()).isEqualTo("DELIVERED_TO_USER");
        assertThat(captor.getValue().getEventDate()).isEqualTo(OCCURRED_AT.toString());
        assertThat(captor.getValue().getAcquiredAt()).isEqualTo(NOW.toString());
    }

    @Test
    void process_notifyTypeAcquired_outcomeEventCarriesRecordFieldsAndOccurredAtAsTimestamp() {
        acquireReturns(EventType.READ, true);

        processor.process(buildRequest(), List.of(EventType.READ), OCCURRED_AT);

        ArgumentCaptor<OutcomeEvent> captor = ArgumentCaptor.forClass(OutcomeEvent.class);
        verify(eventBridgeProducer).publishOrThrow(captor.capture());
        OutcomeEvent published = captor.getValue();
        assertThat(published.getRequestId()).isEqualTo(REQUEST_ID);
        assertThat(published.getXPagopaIoConCxId()).isEqualTo("pn-delivery-push");
        assertThat(published.getIoMessageId()).isEqualTo("IO-MSG-001");
        assertThat(published.getNoticeCode()).isEqualTo("NOTICE-001");
        assertThat(published.getEventType()).isEqualTo(EventType.READ);
        assertThat(published.getEventTimestamp()).isEqualTo(OCCURRED_AT);
        assertThat(published.getErrorDetail()).isNull();
    }

    @Test
    void process_requestWithoutPaymentData_outcomeEventHasNullNoticeCode() {
        IOConnectorRequestEntity request = buildRequest();
        request.setPaymentData(null);
        acquireReturns(EventType.READ, true);

        processor.process(request, List.of(EventType.READ), OCCURRED_AT);

        ArgumentCaptor<OutcomeEvent> captor = ArgumentCaptor.forClass(OutcomeEvent.class);
        verify(eventBridgeProducer).publishOrThrow(captor.capture());
        assertThat(captor.getValue().getNoticeCode()).isNull();
    }

    @Test
    void process_readTrueWithTwoTypes_processesEachTypeInSequence() {
        acquireReturns(EventType.DELIVERED_TO_USER, true);
        acquireReturns(EventType.READ, true);

        processor.process(buildRequest(), List.of(EventType.DELIVERED_TO_USER, EventType.READ), OCCURRED_AT);

        InOrder order = inOrder(dao, eventBridgeProducer);
        order.verify(dao).acquireType(eq(REQUEST_ID), eq(EventType.DELIVERED_TO_USER),
                any(IOConnectorRequestEntity.Event.class), eq(true));
        order.verify(dao).raiseStatus(REQUEST_ID, EventType.DELIVERED_TO_USER);
        order.verify(eventBridgeProducer).publishOrThrow(any(OutcomeEvent.class));
        order.verify(dao).removePendingType(REQUEST_ID, EventType.DELIVERED_TO_USER);
        order.verify(dao).acquireType(eq(REQUEST_ID), eq(EventType.READ),
                any(IOConnectorRequestEntity.Event.class), eq(true));
        order.verify(dao).raiseStatus(REQUEST_ID, EventType.READ);
        order.verify(eventBridgeProducer).publishOrThrow(any(OutcomeEvent.class));
        order.verify(dao).removePendingType(REQUEST_ID, EventType.READ);

        ArgumentCaptor<OutcomeEvent> captor = ArgumentCaptor.forClass(OutcomeEvent.class);
        verify(eventBridgeProducer, times(2)).publishOrThrow(captor.capture());
        assertThat(captor.getAllValues()).extracting(OutcomeEvent::getEventType)
                .containsExactly(EventType.DELIVERED_TO_USER, EventType.READ);
        assertThat(captor.getAllValues()).extracting(OutcomeEvent::getEventTimestamp)
                .containsOnly(OCCURRED_AT);
    }

    @Test
    void process_outOfOrderEvents_publishesBothAndAlwaysAttemptsRankRaise() {
        acquireReturns(EventType.READ, true);
        acquireReturns(EventType.DELIVERED_TO_USER, true);
        Instant earlier = OCCURRED_AT.minusSeconds(60);

        processor.process(buildRequest(), List.of(EventType.READ), OCCURRED_AT);
        processor.process(buildRequest(), List.of(EventType.DELIVERED_TO_USER), earlier);

        InOrder order = inOrder(dao, eventBridgeProducer);
        order.verify(dao).raiseStatus(REQUEST_ID, EventType.READ);
        order.verify(dao).raiseStatus(REQUEST_ID, EventType.DELIVERED_TO_USER);
        ArgumentCaptor<OutcomeEvent> captor = ArgumentCaptor.forClass(OutcomeEvent.class);
        verify(eventBridgeProducer, times(2)).publishOrThrow(captor.capture());
        assertThat(captor.getAllValues().get(0).getEventTimestamp()).isEqualTo(OCCURRED_AT);
        assertThat(captor.getAllValues().get(1).getEventTimestamp()).isEqualTo(earlier);
    }

    @Test
    void process_duplicateEvent_typeNoLongerPending_doesNotPublishNorRemovePending() {
        acquireReturns(EventType.READ, false);
        when(dao.findByIdConsistentRead(REQUEST_ID)).thenReturn(Optional.of(buildRequest()));

        processor.process(buildRequest(), List.of(EventType.READ), OCCURRED_AT);

        verify(eventBridgeProducer, never()).publishOrThrow(any());
        verify(eventBridgeProducer, never()).publish(any());
        verify(dao, never()).removePendingType(any(), any());
    }

    @Test
    void process_duplicateEvent_typePendingAndAcquiredLongAgo_publishesAndRemovesPending() {
        acquireReturns(EventType.READ, false);
        when(dao.findByIdConsistentRead(REQUEST_ID))
                .thenReturn(Optional.of(pendingRequest(EventType.READ, acquiredSecondsAgo(120))));

        processor.process(buildRequest(), List.of(EventType.READ), OCCURRED_AT);

        InOrder order = inOrder(dao, eventBridgeProducer);
        order.verify(dao).findByIdConsistentRead(REQUEST_ID);
        order.verify(eventBridgeProducer).publishOrThrow(any(OutcomeEvent.class));
        order.verify(dao).removePendingType(REQUEST_ID, EventType.READ);
    }

    @Test
    void process_duplicateEvent_typePendingButAcquiredRecently_doesNotPublishNorRemovePending() {
        acquireReturns(EventType.READ, false);
        when(dao.findByIdConsistentRead(REQUEST_ID))
                .thenReturn(Optional.of(pendingRequest(EventType.READ, acquiredSecondsAgo(5))));

        processor.process(buildRequest(), List.of(EventType.READ), OCCURRED_AT);

        verify(eventBridgeProducer, never()).publishOrThrow(any());
        verify(dao, never()).removePendingType(any(), any());
    }

    @Test
    void process_duplicateEvent_acquiredExactlyAtThreshold_doesNotPublish() {
        acquireReturns(EventType.READ, false);
        when(dao.findByIdConsistentRead(REQUEST_ID))
                .thenReturn(Optional.of(pendingRequest(EventType.READ, acquiredSecondsAgo(MIN_AGE_SECONDS))));

        processor.process(buildRequest(), List.of(EventType.READ), OCCURRED_AT);

        verify(eventBridgeProducer, never()).publishOrThrow(any());
        verify(dao, never()).removePendingType(any(), any());
    }

    @Test
    void process_duplicateEvent_acquiredJustOverThreshold_publishes() {
        acquireReturns(EventType.READ, false);
        IOConnectorRequestEntity current = pendingRequest(EventType.READ, NOW.minusSeconds(MIN_AGE_SECONDS)
                .minusMillis(1));
        when(dao.findByIdConsistentRead(REQUEST_ID)).thenReturn(Optional.of(current));

        processor.process(buildRequest(), List.of(EventType.READ), OCCURRED_AT);

        verify(eventBridgeProducer, times(1)).publishOrThrow(any(OutcomeEvent.class));
        verify(dao).removePendingType(REQUEST_ID, EventType.READ);
    }

    @Test
    void process_duplicateEvent_typePendingWithoutAcquiredAt_publishes() {
        acquireReturns(EventType.READ, false);
        when(dao.findByIdConsistentRead(REQUEST_ID))
                .thenReturn(Optional.of(pendingRequest(EventType.READ, null)));

        processor.process(buildRequest(), List.of(EventType.READ), OCCURRED_AT);

        verify(eventBridgeProducer, times(1)).publishOrThrow(any(OutcomeEvent.class));
        verify(dao).removePendingType(REQUEST_ID, EventType.READ);
    }

    @Test
    void process_duplicateEvent_typePendingWithoutEventListElement_publishes() {
        acquireReturns(EventType.READ, false);
        IOConnectorRequestEntity current = buildRequest();
        current.setPendingTypes(Set.of("READ"));
        when(dao.findByIdConsistentRead(REQUEST_ID)).thenReturn(Optional.of(current));

        processor.process(buildRequest(), List.of(EventType.READ), OCCURRED_AT);

        verify(eventBridgeProducer, times(1)).publishOrThrow(any(OutcomeEvent.class));
        verify(dao).removePendingType(REQUEST_ID, EventType.READ);
    }

    @Test
    void process_duplicateEvent_ageIsEvaluatedOnTheElementOfTheSameType() {
        acquireReturns(EventType.READ, false);
        IOConnectorRequestEntity current = pendingRequest(EventType.READ, acquiredSecondsAgo(5));
        current.setEventList(List.of(
                IOConnectorRequestEntity.Event.builder().status("DELIVERED_TO_USER")
                        .acquiredAt(acquiredSecondsAgo(500).toString()).build(),
                current.getEventList().get(0)));
        when(dao.findByIdConsistentRead(REQUEST_ID)).thenReturn(Optional.of(current));

        processor.process(buildRequest(), List.of(EventType.READ), OCCURRED_AT);

        verify(eventBridgeProducer, never()).publishOrThrow(any());
    }

    @Test
    void process_duplicateEvent_stillAttemptsRankRaiseToCoverCrashBetweenAcquireAndRank() {
        acquireReturns(EventType.READ, false);

        processor.process(buildRequest(), List.of(EventType.READ), OCCURRED_AT);

        verify(dao).raiseStatus(REQUEST_ID, EventType.READ);
    }

    @Test
    void process_retryOfSameEvent_publishesOnlyOnce() {
        when(dao.acquireType(eq(REQUEST_ID), eq(EventType.READ),
                any(IOConnectorRequestEntity.Event.class), eq(true)))
                .thenReturn(true, false);

        processor.process(buildRequest(), List.of(EventType.READ), OCCURRED_AT);
        processor.process(buildRequest(), List.of(EventType.READ), OCCURRED_AT);

        verify(eventBridgeProducer, times(1)).publishOrThrow(any(OutcomeEvent.class));
        verify(dao, times(1)).removePendingType(REQUEST_ID, EventType.READ);
    }

    @Test
    void process_ioDeliveryFailed_acquiredWithoutPendingAndNotPublished() {
        acquireReturns(EventType.IO_DELIVERY_FAILED, true);

        processor.process(buildRequest(), List.of(EventType.IO_DELIVERY_FAILED), OCCURRED_AT);

        verify(dao).acquireType(eq(REQUEST_ID), eq(EventType.IO_DELIVERY_FAILED),
                any(IOConnectorRequestEntity.Event.class), eq(false));
        verify(dao).raiseStatus(REQUEST_ID, EventType.IO_DELIVERY_FAILED);
        verify(eventBridgeProducer, never()).publishOrThrow(any());
        verify(dao, never()).removePendingType(any(), any());
    }

    @Test
    void process_ioDeliveryFailedAlreadyAcquired_neverPublishesNorReadsPending() {
        acquireReturns(EventType.IO_DELIVERY_FAILED, false);

        processor.process(buildRequest(), List.of(EventType.IO_DELIVERY_FAILED), OCCURRED_AT);

        verify(eventBridgeProducer, never()).publishOrThrow(any());
        verify(dao, never()).removePendingType(any(), any());
        verify(dao, never()).findByIdConsistentRead(any());
    }

    @Test
    void process_publishThrows_propagatesAndTypeStaysPending() {
        acquireReturns(EventType.DELIVERED_TO_USER, true);
        doThrow(new PnInternalException("publish failed", "ERR"))
                .when(eventBridgeProducer).publishOrThrow(any(OutcomeEvent.class));
        IOConnectorRequestEntity request = buildRequest();
        List<EventType> types = List.of(EventType.DELIVERED_TO_USER);

        assertThatThrownBy(() -> processor.process(request, types, OCCURRED_AT))
                .isInstanceOf(PnInternalException.class);

        verify(dao).acquireType(eq(REQUEST_ID), eq(EventType.DELIVERED_TO_USER),
                any(IOConnectorRequestEntity.Event.class), eq(true));
        verify(dao, never()).removePendingType(any(), any());
    }

    @Test
    void process_publishThrowsOnFirstOfTwoTypes_secondTypeNotAcquiredAndNothingRemoved() {
        acquireReturns(EventType.DELIVERED_TO_USER, true);
        doThrow(new PnInternalException("publish failed", "ERR"))
                .when(eventBridgeProducer).publishOrThrow(any(OutcomeEvent.class));
        IOConnectorRequestEntity request = buildRequest();
        List<EventType> types = List.of(EventType.DELIVERED_TO_USER, EventType.READ);

        assertThatThrownBy(() -> processor.process(request, types, OCCURRED_AT))
                .isInstanceOf(PnInternalException.class);

        verify(dao, never()).acquireType(any(), eq(EventType.READ), any(), any(Boolean.class));
        verify(dao, never()).removePendingType(any(), any());
    }

    @Test
    void process_failedEntryCountFromEventBridge_throwsAndTypeStaysPending() {
        EventBridgeClient client = mock(EventBridgeClient.class);
        PnIoConnectorConfig busConfig = mock(PnIoConnectorConfig.class);
        when(busConfig.getEventBridgeBusName()).thenReturn("pn-io-connector-bus");
        when(client.putEvents(any(PutEventsRequest.class)))
                .thenReturn(PutEventsResponse.builder()
                        .failedEntryCount(1)
                        .entries(PutEventsResultEntry.builder().errorCode("InternalFailure").build())
                        .build());
        ObjectMapper objectMapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        WebhookOutcomeProcessor realProducerProcessor =
                new WebhookOutcomeProcessor(dao, new EventBridgeProducer(client, busConfig, objectMapper),
                        config, Clock.fixed(NOW, ZoneOffset.UTC));
        acquireReturns(EventType.READ, true);
        IOConnectorRequestEntity request = buildRequest();
        List<EventType> types = List.of(EventType.READ);

        assertThatThrownBy(() -> realProducerProcessor.process(request, types, OCCURRED_AT))
                .isInstanceOf(PnInternalException.class);

        verify(client).putEvents(any(PutEventsRequest.class));
        verify(dao, never()).removePendingType(any(), any());
    }

    @Test
    void process_duplicateAfterFailedPublish_republishesPendingTypeOfTheEvent() {
        acquireReturns(EventType.DELIVERED_TO_USER, false);
        when(dao.findByIdConsistentRead(REQUEST_ID)).thenReturn(
                Optional.of(pendingRequest(EventType.DELIVERED_TO_USER, acquiredSecondsAgo(120))));

        processor.process(buildRequest(), List.of(EventType.DELIVERED_TO_USER), OCCURRED_AT);

        InOrder order = inOrder(dao, eventBridgeProducer);
        order.verify(dao).raiseStatus(REQUEST_ID, EventType.DELIVERED_TO_USER);
        order.verify(dao).findByIdConsistentRead(REQUEST_ID);
        order.verify(eventBridgeProducer).publishOrThrow(any(OutcomeEvent.class));
        order.verify(dao).removePendingType(REQUEST_ID, EventType.DELIVERED_TO_USER);
        ArgumentCaptor<OutcomeEvent> captor = ArgumentCaptor.forClass(OutcomeEvent.class);
        verify(eventBridgeProducer).publishOrThrow(captor.capture());
        assertThat(captor.getValue().getEventType()).isEqualTo(EventType.DELIVERED_TO_USER);
        assertThat(captor.getValue().getEventTimestamp()).isEqualTo(OCCURRED_AT);
    }

    @Test
    void process_pendingTypeRepublishedByLaterEvent_timestampIsTheEventDateOfTheAcquiredType() {
        acquireReturns(EventType.DELIVERED_TO_USER, false);
        acquireReturns(EventType.READ, true);
        when(dao.findByIdConsistentRead(REQUEST_ID)).thenReturn(
                Optional.of(pendingRequest(EventType.DELIVERED_TO_USER, acquiredSecondsAgo(120))));
        Instant later = OCCURRED_AT.plusSeconds(600);

        processor.process(buildRequest(), List.of(EventType.DELIVERED_TO_USER, EventType.READ), later);

        ArgumentCaptor<OutcomeEvent> captor = ArgumentCaptor.forClass(OutcomeEvent.class);
        verify(eventBridgeProducer, times(2)).publishOrThrow(captor.capture());
        assertThat(captor.getAllValues()).extracting(OutcomeEvent::getEventType)
                .containsExactly(EventType.DELIVERED_TO_USER, EventType.READ);
        assertThat(captor.getAllValues()).extracting(OutcomeEvent::getEventTimestamp)
                .containsExactly(OCCURRED_AT, later);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"not-an-instant", ""})
    void process_pendingTypeRepublishedWithMissingOrInvalidEventDate_usesCurrentOccurredAt(String eventDate) {
        acquireReturns(EventType.DELIVERED_TO_USER, false);
        IOConnectorRequestEntity current = pendingRequest(EventType.DELIVERED_TO_USER, acquiredSecondsAgo(120));
        current.getEventList().get(0).setEventDate(eventDate);
        when(dao.findByIdConsistentRead(REQUEST_ID)).thenReturn(Optional.of(current));
        Instant later = OCCURRED_AT.plusSeconds(600);

        processor.process(buildRequest(), List.of(EventType.DELIVERED_TO_USER), later);

        ArgumentCaptor<OutcomeEvent> captor = ArgumentCaptor.forClass(OutcomeEvent.class);
        verify(eventBridgeProducer).publishOrThrow(captor.capture());
        assertThat(captor.getValue().getEventTimestamp()).isEqualTo(later);
    }

    @Test
    void process_duplicateOnlyRepublishesTypesOfTheEventNotOtherPendingOnes() {
        acquireReturns(EventType.READ, false);
        IOConnectorRequestEntity current = pendingRequest(EventType.READ, acquiredSecondsAgo(120));
        current.setPendingTypes(Set.of("READ", "DELIVERED_TO_USER"));
        when(dao.findByIdConsistentRead(REQUEST_ID)).thenReturn(Optional.of(current));

        processor.process(buildRequest(), List.of(EventType.READ), OCCURRED_AT);

        ArgumentCaptor<OutcomeEvent> captor = ArgumentCaptor.forClass(OutcomeEvent.class);
        verify(eventBridgeProducer, times(1)).publishOrThrow(captor.capture());
        assertThat(captor.getValue().getEventType()).isEqualTo(EventType.READ);
        verify(dao).removePendingType(REQUEST_ID, EventType.READ);
        verify(dao, never()).removePendingType(REQUEST_ID, EventType.DELIVERED_TO_USER);
    }

    @Test
    void process_duplicateWithTypeAlreadyPublished_doesNotRepublish() {
        acquireReturns(EventType.READ, false);
        IOConnectorRequestEntity current = buildRequest();
        current.setPendingTypes(Set.of("DELIVERED_TO_USER"));
        when(dao.findByIdConsistentRead(REQUEST_ID)).thenReturn(Optional.of(current));

        processor.process(buildRequest(), List.of(EventType.READ), OCCURRED_AT);

        verify(eventBridgeProducer, never()).publishOrThrow(any());
        verify(dao, never()).removePendingType(any(), any());
    }

    @Test
    void process_duplicateWithNullPendingTypes_isTreatedAsEmpty() {
        acquireReturns(EventType.READ, false);
        when(dao.findByIdConsistentRead(REQUEST_ID)).thenReturn(Optional.of(buildRequest()));

        processor.process(buildRequest(), List.of(EventType.READ), OCCURRED_AT);

        verify(eventBridgeProducer, never()).publishOrThrow(any());
        verify(dao, never()).removePendingType(any(), any());
    }

    @Test
    void process_typeAcquiredNow_publishesOnceWithoutReadingPending() {
        acquireReturns(EventType.READ, true);

        processor.process(buildRequest(), List.of(EventType.READ), OCCURRED_AT);

        verify(eventBridgeProducer, times(1)).publishOrThrow(any(OutcomeEvent.class));
        verify(dao, times(1)).removePendingType(REQUEST_ID, EventType.READ);
        verify(dao, never()).findByIdConsistentRead(any());
    }

    @Test
    void process_duplicateRepublishFails_propagatesAndKeepsPending() {
        acquireReturns(EventType.READ, false);
        when(dao.findByIdConsistentRead(REQUEST_ID))
                .thenReturn(Optional.of(pendingRequest(EventType.READ, acquiredSecondsAgo(120))));
        doThrow(new PnInternalException("publish failed", "ERR"))
                .when(eventBridgeProducer).publishOrThrow(any(OutcomeEvent.class));
        IOConnectorRequestEntity request = buildRequest();
        List<EventType> types = List.of(EventType.READ);

        assertThatThrownBy(() -> processor.process(request, types, OCCURRED_AT))
                .isInstanceOf(PnInternalException.class);

        verify(dao, never()).removePendingType(any(), any());
    }

    @Test
    void process_emptyTypes_doesNothing() {
        processor.process(buildRequest(), List.of(), OCCURRED_AT);

        verifyNoInteractions(dao, eventBridgeProducer);
    }
}
