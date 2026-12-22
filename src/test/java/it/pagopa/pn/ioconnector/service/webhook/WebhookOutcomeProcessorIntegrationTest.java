package it.pagopa.pn.ioconnector.service.webhook;

import it.pagopa.pn.commons.exceptions.PnInternalException;
import it.pagopa.pn.ioconnector.config.PnIoConnectorConfig;
import it.pagopa.pn.ioconnector.localstack.LocalStackTestConfig;
import it.pagopa.pn.ioconnector.middleware.db.IOConnectorRequestDao;
import it.pagopa.pn.ioconnector.middleware.db.entities.IOConnectorRequestEntity;
import it.pagopa.pn.ioconnector.model.EventType;
import it.pagopa.pn.ioconnector.model.OutcomeEvent;
import it.pagopa.pn.ioconnector.service.eventbridge.EventBridgeProducer;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@SpringBootTest
@Import(LocalStackTestConfig.class)
class WebhookOutcomeProcessorIntegrationTest {

    private static final Instant OCCURRED_AT = Instant.parse("2026-12-01T10:15:30Z");

    @Autowired
    private WebhookOutcomeProcessor processor;

    @Autowired
    private IOConnectorRequestDao dao;

    @Autowired
    private PnIoConnectorConfig config;

    @MockitoBean
    private EventBridgeProducer eventBridgeProducer;

    private final MutableClock clock = new MutableClock(Instant.now());

    private WebhookOutcomeProcessor clockedProcessor() {
        return new WebhookOutcomeProcessor(dao, eventBridgeProducer, config, clock);
    }

    private IOConnectorRequestEntity saved(String requestId) {
        IOConnectorRequestEntity entity = IOConnectorRequestEntity.builder()
                .requestId(requestId)
                .iun("IUN-001")
                .xPagopaIoConCxId("pn-delivery-push")
                .ioMessageId("IO-MSG-" + requestId)
                .status("SENT_TO_IO")
                .createdAt(Instant.now().toString())
                .updatedAt(Instant.now().toString())
                .build();
        dao.save(entity);
        return entity;
    }

    @Test
    void process_processedAndReadTrueInParallel_noLossAndNoDuplicates() throws Exception {
        int iterations = 15;
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < iterations; i++) {
                String requestId = "REQ-WH-CONC-" + i;
                IOConnectorRequestEntity request = saved(requestId);
                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<?> processed = executor.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    processor.process(request, List.of(EventType.DELIVERED_TO_USER), OCCURRED_AT);
                    return null;
                });
                Future<?> readTrue = executor.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    processor.process(request, List.of(EventType.DELIVERED_TO_USER, EventType.READ), OCCURRED_AT);
                    return null;
                });
                processed.get(30, TimeUnit.SECONDS);
                readTrue.get(30, TimeUnit.SECONDS);

                IOConnectorRequestEntity fromDb = dao.findByIdConsistentRead(requestId).orElseThrow();
                assertThat(fromDb.getReachedTypes()).containsExactlyInAnyOrder("DELIVERED_TO_USER", "READ");
                assertThat(fromDb.getEventList()).extracting(IOConnectorRequestEntity.Event::getStatus)
                        .containsExactlyInAnyOrder("DELIVERED_TO_USER", "READ");
                assertThat(fromDb.getPendingTypes()).isNull();
                assertThat(fromDb.getStatusRank()).isEqualTo(40);
                assertThat(fromDb.getStatus()).isEqualTo("READ");
            }
        } finally {
            executor.shutdownNow();
        }

        ArgumentCaptor<OutcomeEvent> captor = ArgumentCaptor.forClass(OutcomeEvent.class);
        verify(eventBridgeProducer, times(iterations * 2)).publishOrThrow(captor.capture());
        for (int i = 0; i < iterations; i++) {
            String requestId = "REQ-WH-CONC-" + i;
            List<EventType> published = captor.getAllValues().stream()
                    .filter(e -> requestId.equals(e.getRequestId()))
                    .map(OutcomeEvent::getEventType)
                    .toList();
            assertThat(published).containsExactlyInAnyOrder(EventType.DELIVERED_TO_USER, EventType.READ);
        }
    }

    @Test
    void process_publishFailsThenSameEventAfterThreshold_republishesPendingTypeAndClearsPending() {
        reset(eventBridgeProducer);
        WebhookOutcomeProcessor clocked = clockedProcessor();
        IOConnectorRequestEntity request = saved("REQ-WH-REDELIVERY-001");
        doThrow(new PnInternalException("publish failed", "ERR"))
                .when(eventBridgeProducer).publishOrThrow(any(OutcomeEvent.class));
        List<EventType> types = List.of(EventType.DELIVERED_TO_USER);

        assertThatThrownBy(() -> clocked.process(request, types, OCCURRED_AT))
                .isInstanceOf(PnInternalException.class);

        IOConnectorRequestEntity afterFailure = dao.findByIdConsistentRead("REQ-WH-REDELIVERY-001").orElseThrow();
        assertThat(afterFailure.getReachedTypes()).containsExactly("DELIVERED_TO_USER");
        assertThat(afterFailure.getPendingTypes()).containsExactly("DELIVERED_TO_USER");
        assertThat(afterFailure.getStatusRank()).isEqualTo(30);

        reset(eventBridgeProducer);
        clock.advance(Duration.ofSeconds(config.getWebhookPendingRepublishMinAgeSeconds() + 1L));
        clocked.process(request, types, OCCURRED_AT);

        verify(eventBridgeProducer, times(1)).publishOrThrow(any(OutcomeEvent.class));
        IOConnectorRequestEntity afterRedelivery = dao.findByIdConsistentRead("REQ-WH-REDELIVERY-001").orElseThrow();
        assertThat(afterRedelivery.getPendingTypes()).isNull();
        assertThat(afterRedelivery.getEventList()).hasSize(1);
    }

    @Test
    void process_processedPublishFailedThenReadTrueAfterThreshold_republishesDeliveredWithOriginalTimestamp() {
        WebhookOutcomeProcessor clocked = clockedProcessor();
        IOConnectorRequestEntity request = saved("REQ-WH-TS-001");
        doThrow(new PnInternalException("publish failed", "ERR"))
                .when(eventBridgeProducer).publishOrThrow(any(OutcomeEvent.class));
        List<EventType> processedTypes = List.of(EventType.DELIVERED_TO_USER);
        assertThatThrownBy(() -> clocked.process(request, processedTypes, OCCURRED_AT))
                .isInstanceOf(PnInternalException.class);

        reset(eventBridgeProducer);
        clock.advance(Duration.ofSeconds(config.getWebhookPendingRepublishMinAgeSeconds() + 1L));
        Instant readAt = OCCURRED_AT.plusSeconds(600);
        clocked.process(request, List.of(EventType.DELIVERED_TO_USER, EventType.READ), readAt);

        ArgumentCaptor<OutcomeEvent> captor = ArgumentCaptor.forClass(OutcomeEvent.class);
        verify(eventBridgeProducer, times(2)).publishOrThrow(captor.capture());
        assertThat(captor.getAllValues()).extracting(OutcomeEvent::getEventType)
                .containsExactly(EventType.DELIVERED_TO_USER, EventType.READ);
        assertThat(captor.getAllValues()).extracting(OutcomeEvent::getEventTimestamp)
                .containsExactly(OCCURRED_AT, readAt);
        assertThat(dao.findByIdConsistentRead("REQ-WH-TS-001").orElseThrow().getPendingTypes()).isNull();
    }

    @Test
    void process_publishFailsThenSameEventBeforeThreshold_doesNotPublishAndKeepsPending() {
        WebhookOutcomeProcessor clocked = clockedProcessor();
        IOConnectorRequestEntity request = saved("REQ-WH-BEFORE-001");
        doThrow(new PnInternalException("publish failed", "ERR"))
                .when(eventBridgeProducer).publishOrThrow(any(OutcomeEvent.class));
        List<EventType> types = List.of(EventType.READ);
        assertThatThrownBy(() -> clocked.process(request, types, OCCURRED_AT))
                .isInstanceOf(PnInternalException.class);

        reset(eventBridgeProducer);
        clock.advance(Duration.ofSeconds(config.getWebhookPendingRepublishMinAgeSeconds() - 1L));
        clocked.process(request, types, OCCURRED_AT);

        verify(eventBridgeProducer, never()).publishOrThrow(any());
        assertThat(dao.findByIdConsistentRead("REQ-WH-BEFORE-001").orElseThrow().getPendingTypes())
                .containsExactly("READ");
    }

    @Test
    void process_typeAcquired_persistsAcquiredAtFromClockAndOccurredAtAsEventDate() {
        WebhookOutcomeProcessor clocked = clockedProcessor();
        IOConnectorRequestEntity request = saved("REQ-WH-ACQAT-001");

        clocked.process(request, List.of(EventType.READ), OCCURRED_AT);

        IOConnectorRequestEntity fromDb = dao.findByIdConsistentRead("REQ-WH-ACQAT-001").orElseThrow();
        assertThat(fromDb.getEventList()).hasSize(1);
        assertThat(fromDb.getEventList().get(0).getAcquiredAt()).isEqualTo(clock.instant().toString());
        assertThat(fromDb.getEventList().get(0).getEventDate()).isEqualTo(OCCURRED_AT.toString());
    }

    @Test
    void process_duplicateWithTypeNoLongerPending_doesNotPublish() {
        IOConnectorRequestEntity request = saved("REQ-WH-NOTPENDING-001");
        List<EventType> types = List.of(EventType.READ);
        processor.process(request, types, OCCURRED_AT);

        reset(eventBridgeProducer);
        processor.process(request, types, OCCURRED_AT);

        verify(eventBridgeProducer, never()).publishOrThrow(any());
        assertThat(dao.findByIdConsistentRead("REQ-WH-NOTPENDING-001").orElseThrow().getPendingTypes()).isNull();
    }

    @Test
    void process_lateFailedAfterRead_keepsHighestRankAndDoesNotNotify() {
        IOConnectorRequestEntity request = saved("REQ-WH-LATEFAILED-001");

        processor.process(request, List.of(EventType.READ), OCCURRED_AT);
        processor.process(request, List.of(EventType.IO_DELIVERY_FAILED), OCCURRED_AT.plusSeconds(5));

        IOConnectorRequestEntity fromDb = dao.findByIdConsistentRead("REQ-WH-LATEFAILED-001").orElseThrow();
        assertThat(fromDb.getStatusRank()).isEqualTo(EventType.IO_DELIVERY_FAILED.getProgressionRank());
        assertThat(fromDb.getStatus()).isEqualTo("IO_DELIVERY_FAILED");
        assertThat(fromDb.getReachedTypes()).containsExactlyInAnyOrder("READ", "IO_DELIVERY_FAILED");
        assertThat(fromDb.getPendingTypes()).isNull();
        ArgumentCaptor<OutcomeEvent> captor = ArgumentCaptor.forClass(OutcomeEvent.class);
        verify(eventBridgeProducer, times(1)).publishOrThrow(captor.capture());
        assertThat(captor.getAllValues()).extracting(OutcomeEvent::getEventType)
                .containsExactly(EventType.READ);
    }

    @Test
    void process_sameTypeConcurrentWithSecondMessageWithinThreshold_publishesOnce() throws Exception {
        IOConnectorRequestEntity request = saved("REQ-WH-DUPLICATE-001");
        List<EventType> types = List.of(EventType.DELIVERED_TO_USER);
        CountDownLatch firstPublishEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstPublish = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        doAnswer(invocation -> {
            if (calls.incrementAndGet() == 1) {
                firstPublishEntered.countDown();
                releaseFirstPublish.await(30, TimeUnit.SECONDS);
            }
            return null;
        }).when(eventBridgeProducer).publishOrThrow(any(OutcomeEvent.class));
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> first = executor.submit(() -> processor.process(request, types, OCCURRED_AT));
            assertThat(firstPublishEntered.await(30, TimeUnit.SECONDS)).isTrue();

            processor.process(request, types, OCCURRED_AT);

            releaseFirstPublish.countDown();
            first.get(30, TimeUnit.SECONDS);
        } finally {
            releaseFirstPublish.countDown();
            executor.shutdownNow();
        }

        ArgumentCaptor<OutcomeEvent> captor = ArgumentCaptor.forClass(OutcomeEvent.class);
        verify(eventBridgeProducer, times(1)).publishOrThrow(captor.capture());
        assertThat(captor.getAllValues()).extracting(OutcomeEvent::getEventType)
                .containsExactly(EventType.DELIVERED_TO_USER);
        IOConnectorRequestEntity fromDb = dao.findByIdConsistentRead("REQ-WH-DUPLICATE-001").orElseThrow();
        assertThat(fromDb.getPendingTypes()).isNull();
        assertThat(fromDb.getEventList()).extracting(IOConnectorRequestEntity.Event::getStatus)
                .containsExactly("DELIVERED_TO_USER");
    }
}
