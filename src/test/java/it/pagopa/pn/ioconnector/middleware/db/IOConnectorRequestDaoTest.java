package it.pagopa.pn.ioconnector.middleware.db;

import it.pagopa.pn.ioconnector.config.PnIoConnectorConfig;
import it.pagopa.pn.ioconnector.localstack.LocalStackTestConfig;
import it.pagopa.pn.ioconnector.middleware.db.entities.IOConnectorRequestEntity;
import it.pagopa.pn.ioconnector.model.EventType;
import it.pagopa.pn.ioconnector.model.OutcomeSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Import(LocalStackTestConfig.class)
class IOConnectorRequestDaoTest {

    @Autowired
    private IOConnectorRequestDao dao;

    @Autowired
    private DynamoDbClient dynamoDbClient;

    @Autowired
    private PnIoConnectorConfig config;

    private Map<String, AttributeValue> rawItem(String requestId) {
        return dynamoDbClient.getItem(GetItemRequest.builder()
                .tableName(config.getDynamodbTableName())
                .key(Map.of(IOConnectorRequestEntity.COL_REQUEST_ID, AttributeValue.builder().s(requestId).build()))
                .consistentRead(true)
                .build()).item();
    }

    private IOConnectorRequestEntity.Event event(EventType type) {
        return IOConnectorRequestEntity.Event.builder()
                .eventDate(Instant.now().toString())
                .status(type.name())
                .build();
    }

    private IOConnectorRequestEntity saved(String requestId) {
        dao.save(buildEntity(requestId));
        return dao.findById(requestId).orElseThrow();
    }

    private IOConnectorRequestEntity buildEntity(String requestId) {
        return IOConnectorRequestEntity.builder()
                .requestId(requestId)
                .iun("IUN-001")
                .xPagopaIoConCxId("pn-delivery-push")
                .senderServiceId("SVC-001")
                .subject("Test subject")
                .markdown("Test body")
                .status("ACCEPTED")
                .createdAt(Instant.now().toString())
                .updatedAt(Instant.now().toString())
                .build();
    }

    private IOConnectorRequestEntity savedWithOldUpdatedAt(String requestId) {
        IOConnectorRequestEntity entity = buildEntity(requestId);
        entity.setUpdatedAt("2020-01-01T00:00:00Z");
        dao.save(entity);
        return entity;
    }

    @Test
    void save_WhenValidEntity_ThenPersistsSuccessfully() {
        IOConnectorRequestEntity entity = buildEntity("REQ-SAVE-001");

        dao.save(entity);

        Optional<IOConnectorRequestEntity> result = dao.findById("REQ-SAVE-001");
        assertThat(result).isPresent();
        assertThat(result.get().getRequestId()).isEqualTo("REQ-SAVE-001");
    }

    @Test
    void findById_WhenEntityExists_ThenReturnsIt() {
        IOConnectorRequestEntity entity = buildEntity("REQ-FIND-001");
        dao.save(entity);

        Optional<IOConnectorRequestEntity> result = dao.findById("REQ-FIND-001");

        assertThat(result).isPresent();
        assertThat(result.get().getRequestId()).isEqualTo("REQ-FIND-001");
        assertThat(result.get().getIun()).isEqualTo("IUN-001");
        assertThat(result.get().getStatus()).isEqualTo("ACCEPTED");
    }

    @Test
    void findById_WhenEntityNotExists_ThenReturnsEmpty() {
        Optional<IOConnectorRequestEntity> result = dao.findById("NOT-EXISTS");

        assertThat(result).isEmpty();
    }

    @Test
    void findByIoMessageId_WhenEntityExists_ThenReturnsViaGsi() {
        IOConnectorRequestEntity entity = buildEntity("REQ-GSI-001");
        entity.setIoMessageId("IO-MSG-001");
        dao.save(entity);

        Optional<IOConnectorRequestEntity> result = dao.findByIoMessageId("IO-MSG-001");

        assertThat(result).isPresent();
        assertThat(result.get().getRequestId()).isEqualTo("REQ-GSI-001");
        assertThat(result.get().getIoMessageId()).isEqualTo("IO-MSG-001");
    }

    @Test
    void findByIoMessageId_WhenNotExists_ThenReturnsEmpty() {
        Optional<IOConnectorRequestEntity> result = dao.findByIoMessageId("IO-MSG-NOT-EXISTS");

        assertThat(result).isEmpty();
    }

    @Test
    void update_WhenEntityExists_ThenUpdatesFields() {
        IOConnectorRequestEntity entity = buildEntity("REQ-UPD-001");
        dao.save(entity);

        entity.setStatus("SENT_TO_IO");
        entity.setIoMessageId("IO-MSG-UPD-001");
        IOConnectorRequestEntity updated = dao.update(entity);

        assertThat(updated.getStatus()).isEqualTo("SENT_TO_IO");
        assertThat(updated.getIoMessageId()).isEqualTo("IO-MSG-UPD-001");
    }

    @Test
    void save_WhenIoMessageIdIsNull_ThenSavedEntityHasNullIoMessageId() {
        IOConnectorRequestEntity entity = buildEntity("REQ-NULL-IO-001");

        dao.save(entity);

        Optional<IOConnectorRequestEntity> result = dao.findById("REQ-NULL-IO-001");
        assertThat(result).isPresent();
        assertThat(result.get().getIoMessageId()).isNull();
        assertThat(result.get().getStatus()).isEqualTo("ACCEPTED");
    }

    @Test
    void update_WhenCalled_ThenUpdatedAtIsRefreshedOnPersistedRecord() throws InterruptedException {
        IOConnectorRequestEntity entity = buildEntity("REQ-UPD-TS-001");
        String originalUpdatedAt = entity.getUpdatedAt();
        dao.save(entity);

        Thread.sleep(10);

        IOConnectorRequestEntity partialUpdate = IOConnectorRequestEntity.builder()
                .requestId("REQ-UPD-TS-001")
                .status("SENT_TO_IO")
                .build();
        dao.update(partialUpdate);

        Optional<IOConnectorRequestEntity> fromDb = dao.findById("REQ-UPD-TS-001");
        assertThat(fromDb).isPresent();
        assertThat(fromDb.get().getUpdatedAt()).isNotEqualTo(originalUpdatedAt);
    }

    @Test
    void update_WhenIgnoreNulls_ThenOriginalFieldsNotOverwritten() {
        IOConnectorRequestEntity entity = buildEntity("REQ-ISNULL-001");
        dao.save(entity);

        IOConnectorRequestEntity partialUpdate = IOConnectorRequestEntity.builder()
                .requestId("REQ-ISNULL-001")
                .status("SENDER_NOT_ALLOWED")
                .build();
        dao.update(partialUpdate);

        Optional<IOConnectorRequestEntity> fromDb = dao.findById("REQ-ISNULL-001");
        assertThat(fromDb).isPresent();
        assertThat(fromDb.get().getStatus()).isEqualTo("SENDER_NOT_ALLOWED");
        assertThat(fromDb.get().getIun()).isEqualTo("IUN-001");
        assertThat(fromDb.get().getSubject()).isEqualTo("Test subject");
        assertThat(fromDb.get().getSenderServiceId()).isEqualTo("SVC-001");
        assertThat(fromDb.get().getIoMessageId()).isNull();
    }

    @Test
    void save_WhenSetsAreNull_ThenPersistsAndReadsNullSets() {
        IOConnectorRequestEntity entity = buildEntity("REQ-NULLSET-001");

        dao.save(entity);

        Optional<IOConnectorRequestEntity> fromDb = dao.findById("REQ-NULLSET-001");
        assertThat(fromDb).isPresent();
        assertThat(fromDb.get().getReachedTypes()).isNull();
        assertThat(fromDb.get().getPendingTypes()).isNull();
        assertThat(fromDb.get().getStatusRank()).isNull();
        assertThat(fromDb.get().getOutcomeSource()).isNull();
    }

    @Test
    void update_WhenSetsAreNull_ThenDoesNotFailAndKeepsExistingSets() {
        IOConnectorRequestEntity entity = buildEntity("REQ-NULLSET-002");
        entity.setReachedTypes(Set.of("DELIVERED_TO_USER", "READ"));
        entity.setPendingTypes(Set.of("READ"));
        entity.setStatusRank(40);
        entity.setOutcomeSource("WEBHOOK");
        dao.save(entity);

        dao.update(IOConnectorRequestEntity.builder()
                .requestId("REQ-NULLSET-002")
                .retryStep(1)
                .build());

        Optional<IOConnectorRequestEntity> fromDb = dao.findById("REQ-NULLSET-002");
        assertThat(fromDb).isPresent();
        assertThat(fromDb.get().getReachedTypes()).containsExactlyInAnyOrder("DELIVERED_TO_USER", "READ");
        assertThat(fromDb.get().getPendingTypes()).containsExactly("READ");
        assertThat(fromDb.get().getStatusRank()).isEqualTo(EventType.READ.getProgressionRank());
        assertThat(fromDb.get().getOutcomeSource()).isEqualTo("WEBHOOK");
    }

    @Test
    void update_WhenRecordWithoutSets_ThenUpdatesWithoutSets() {
        IOConnectorRequestEntity entity = buildEntity("REQ-NULLSET-003");
        dao.save(entity);

        IOConnectorRequestEntity updated = dao.update(IOConnectorRequestEntity.builder()
                .requestId("REQ-NULLSET-003")
                .status("SENT_TO_IO")
                .build());

        assertThat(updated.getStatus()).isEqualTo("SENT_TO_IO");
        assertThat(updated.getReachedTypes()).isNull();
        assertThat(updated.getPendingTypes()).isNull();
    }

    @Test
    void acquireType_WhenTypeNotReached_ThenReturnsTrueAndRegistersTypeEventAndPending() {
        saved("REQ-ACQ-001");

        boolean acquired = dao.acquireType("REQ-ACQ-001", EventType.DELIVERED_TO_USER,
                event(EventType.DELIVERED_TO_USER), true);

        assertThat(acquired).isTrue();
        IOConnectorRequestEntity fromDb = dao.findById("REQ-ACQ-001").orElseThrow();
        assertThat(fromDb.getReachedTypes()).containsExactly("DELIVERED_TO_USER");
        assertThat(fromDb.getPendingTypes()).containsExactly("DELIVERED_TO_USER");
        assertThat(fromDb.getEventList()).hasSize(1);
        assertThat(fromDb.getEventList().get(0).getStatus()).isEqualTo("DELIVERED_TO_USER");
        assertThat(fromDb.getStatus()).isEqualTo("ACCEPTED");
    }

    @Test
    void acquireType_WhenEventHasAcquiredAt_ThenPersistsItInEventList() {
        saved("REQ-ACQ-006");
        IOConnectorRequestEntity.Event event = IOConnectorRequestEntity.Event.builder()
                .eventDate("2026-12-01T10:15:30Z")
                .acquiredAt("2026-12-01T12:00:00Z")
                .status(EventType.READ.name())
                .build();

        dao.acquireType("REQ-ACQ-006", EventType.READ, event, true);

        IOConnectorRequestEntity fromDb = dao.findById("REQ-ACQ-006").orElseThrow();
        assertThat(fromDb.getEventList()).hasSize(1);
        assertThat(fromDb.getEventList().get(0).getAcquiredAt()).isEqualTo("2026-12-01T12:00:00Z");
        assertThat(fromDb.getEventList().get(0).getEventDate()).isEqualTo("2026-12-01T10:15:30Z");
    }

    @Test
    void acquireType_WhenTypeAlreadyReached_ThenReturnsFalseAndDoesNotDuplicateEvent() {
        saved("REQ-ACQ-002");
        dao.acquireType("REQ-ACQ-002", EventType.READ, event(EventType.READ), true);

        boolean second = dao.acquireType("REQ-ACQ-002", EventType.READ, event(EventType.READ), true);

        assertThat(second).isFalse();
        IOConnectorRequestEntity fromDb = dao.findById("REQ-ACQ-002").orElseThrow();
        assertThat(fromDb.getEventList()).hasSize(1);
        assertThat(fromDb.getReachedTypes()).containsExactly("READ");
    }

    @Test
    void acquireType_WhenTypeAlreadyReachedAndPublished_ThenDoesNotRestorePending() {
        saved("REQ-ACQ-003");
        dao.acquireType("REQ-ACQ-003", EventType.READ, event(EventType.READ), true);
        dao.removePendingType("REQ-ACQ-003", EventType.READ);

        boolean second = dao.acquireType("REQ-ACQ-003", EventType.READ, event(EventType.READ), true);

        assertThat(second).isFalse();
        assertThat(dao.findById("REQ-ACQ-003").orElseThrow().getPendingTypes()).isNull();
    }

    @Test
    void acquireType_WhenNotPending_ThenRegistersReachedWithoutPendingTypes() {
        saved("REQ-ACQ-004");

        boolean acquired = dao.acquireType("REQ-ACQ-004", EventType.IO_DELIVERY_FAILED,
                event(EventType.IO_DELIVERY_FAILED), false);

        assertThat(acquired).isTrue();
        IOConnectorRequestEntity fromDb = dao.findById("REQ-ACQ-004").orElseThrow();
        assertThat(fromDb.getReachedTypes()).containsExactly("IO_DELIVERY_FAILED");
        assertThat(fromDb.getPendingTypes()).isNull();
        assertThat(rawItem("REQ-ACQ-004")).doesNotContainKey("pendingTypes");
        assertThat(fromDb.getEventList()).hasSize(1);
    }

    @Test
    void acquireType_WhenDifferentTypes_ThenAccumulatesSetsAndEventsInOrder() {
        saved("REQ-ACQ-005");

        boolean first = dao.acquireType("REQ-ACQ-005", EventType.DELIVERED_TO_USER,
                event(EventType.DELIVERED_TO_USER), true);
        boolean second = dao.acquireType("REQ-ACQ-005", EventType.READ, event(EventType.READ), true);

        assertThat(first).isTrue();
        assertThat(second).isTrue();
        IOConnectorRequestEntity fromDb = dao.findById("REQ-ACQ-005").orElseThrow();
        assertThat(fromDb.getReachedTypes()).containsExactlyInAnyOrder("DELIVERED_TO_USER", "READ");
        assertThat(fromDb.getPendingTypes()).containsExactlyInAnyOrder("DELIVERED_TO_USER", "READ");
        assertThat(fromDb.getEventList()).extracting(IOConnectorRequestEntity.Event::getStatus)
                .containsExactly("DELIVERED_TO_USER", "READ");
    }

    @Test
    void acquireType_WhenRecordHasExistingEventList_ThenAppendsToIt() {
        IOConnectorRequestEntity entity = buildEntity("REQ-ACQ-006");
        entity.setEventList(List.of(event(EventType.SENT_TO_IO)));
        dao.save(entity);

        dao.acquireType("REQ-ACQ-006", EventType.DELIVERED_TO_USER, event(EventType.DELIVERED_TO_USER), true);

        assertThat(dao.findById("REQ-ACQ-006").orElseThrow().getEventList())
                .extracting(IOConnectorRequestEntity.Event::getStatus)
                .containsExactly("SENT_TO_IO", "DELIVERED_TO_USER");
    }

    @Test
    void raiseStatus_WhenRecordHasNoStatusRank_ThenSetsRankAndStatus() {
        saved("REQ-RANK-001");

        dao.raiseStatus("REQ-RANK-001", EventType.DELIVERED_TO_USER);

        IOConnectorRequestEntity fromDb = dao.findById("REQ-RANK-001").orElseThrow();
        assertThat(fromDb.getStatusRank()).isEqualTo(EventType.DELIVERED_TO_USER.getProgressionRank());
        assertThat(fromDb.getStatus()).isEqualTo("DELIVERED_TO_USER");
    }

    @Test
    void raiseStatus_WhenHigherRank_ThenRaisesRankAndStatus() {
        saved("REQ-RANK-002");
        dao.raiseStatus("REQ-RANK-002", EventType.DELIVERED_TO_USER);

        dao.raiseStatus("REQ-RANK-002", EventType.READ);

        IOConnectorRequestEntity fromDb = dao.findById("REQ-RANK-002").orElseThrow();
        assertThat(fromDb.getStatusRank()).isEqualTo(EventType.READ.getProgressionRank());
        assertThat(fromDb.getStatus()).isEqualTo("READ");
    }

    @Test
    void raiseStatus_WhenLowerRank_ThenIgnoredWithoutError() {
        saved("REQ-RANK-003");
        dao.raiseStatus("REQ-RANK-003", EventType.READ);

        dao.raiseStatus("REQ-RANK-003", EventType.DELIVERED_TO_USER);

        IOConnectorRequestEntity fromDb = dao.findById("REQ-RANK-003").orElseThrow();
        assertThat(fromDb.getStatusRank()).isEqualTo(EventType.READ.getProgressionRank());
        assertThat(fromDb.getStatus()).isEqualTo("READ");
    }

    @Test
    void raiseStatus_WhenSameRank_ThenIgnoredWithoutError() {
        saved("REQ-RANK-004");
        dao.raiseStatus("REQ-RANK-004", EventType.READ);

        dao.raiseStatus("REQ-RANK-004", EventType.READ);

        IOConnectorRequestEntity fromDb = dao.findById("REQ-RANK-004").orElseThrow();
        assertThat(fromDb.getStatusRank()).isEqualTo(EventType.READ.getProgressionRank());
        assertThat(fromDb.getStatus()).isEqualTo("READ");
    }

    @Test
    void raiseStatus_WhenPaidThenIoDeliveryFailed_ThenRankNeverDecreases() {
        saved("REQ-RANK-005");

        dao.raiseStatus("REQ-RANK-005", EventType.PAID);
        assertThat(dao.findById("REQ-RANK-005").orElseThrow().getStatusRank()).isEqualTo(EventType.PAID.getProgressionRank());

        dao.raiseStatus("REQ-RANK-005", EventType.IO_DELIVERY_FAILED);
        IOConnectorRequestEntity afterFailed = dao.findById("REQ-RANK-005").orElseThrow();
        assertThat(afterFailed.getStatusRank()).isEqualTo(EventType.IO_DELIVERY_FAILED.getProgressionRank());
        assertThat(afterFailed.getStatus()).isEqualTo("IO_DELIVERY_FAILED");

        dao.raiseStatus("REQ-RANK-005", EventType.PAID);
        dao.raiseStatus("REQ-RANK-005", EventType.READ);
        IOConnectorRequestEntity finalState = dao.findById("REQ-RANK-005").orElseThrow();
        assertThat(finalState.getStatusRank()).isEqualTo(EventType.IO_DELIVERY_FAILED.getProgressionRank());
        assertThat(finalState.getStatus()).isEqualTo("IO_DELIVERY_FAILED");
    }

    @Test
    void raiseStatus_WhenFailedBeforePaid_ThenPaidDoesNotLowerRank() {
        saved("REQ-RANK-006");

        dao.raiseStatus("REQ-RANK-006", EventType.IO_DELIVERY_FAILED);
        dao.raiseStatus("REQ-RANK-006", EventType.PAID);

        IOConnectorRequestEntity fromDb = dao.findById("REQ-RANK-006").orElseThrow();
        assertThat(fromDb.getStatusRank()).isEqualTo(EventType.IO_DELIVERY_FAILED.getProgressionRank());
        assertThat(fromDb.getStatus()).isEqualTo("IO_DELIVERY_FAILED");
    }

    @Test
    void removePendingType_WhenOneOfTwo_ThenKeepsTheOther() {
        saved("REQ-PEND-001");
        dao.acquireType("REQ-PEND-001", EventType.DELIVERED_TO_USER, event(EventType.DELIVERED_TO_USER), true);
        dao.acquireType("REQ-PEND-001", EventType.READ, event(EventType.READ), true);

        dao.removePendingType("REQ-PEND-001", EventType.DELIVERED_TO_USER);

        IOConnectorRequestEntity fromDb = dao.findById("REQ-PEND-001").orElseThrow();
        assertThat(fromDb.getPendingTypes()).containsExactly("READ");
        assertThat(fromDb.getReachedTypes()).containsExactlyInAnyOrder("DELIVERED_TO_USER", "READ");
    }

    @Test
    void removePendingType_WhenLastType_ThenAttributeDisappearsAndReadsNull() {
        saved("REQ-PEND-002");
        dao.acquireType("REQ-PEND-002", EventType.DELIVERED_TO_USER, event(EventType.DELIVERED_TO_USER), true);
        dao.acquireType("REQ-PEND-002", EventType.READ, event(EventType.READ), true);

        dao.removePendingType("REQ-PEND-002", EventType.DELIVERED_TO_USER);
        dao.removePendingType("REQ-PEND-002", EventType.READ);

        assertThat(rawItem("REQ-PEND-002")).doesNotContainKey("pendingTypes");
        assertThat(dao.findById("REQ-PEND-002").orElseThrow().getPendingTypes()).isNull();
        assertThat(dao.findById("REQ-PEND-002").orElseThrow().getReachedTypes())
                .containsExactlyInAnyOrder("DELIVERED_TO_USER", "READ");
    }

    @Test
    void removePendingType_WhenTypeNotPending_ThenNoErrorAndNoChange() {
        saved("REQ-PEND-003");
        dao.acquireType("REQ-PEND-003", EventType.READ, event(EventType.READ), true);

        dao.removePendingType("REQ-PEND-003", EventType.DELIVERED_TO_USER);

        assertThat(dao.findById("REQ-PEND-003").orElseThrow().getPendingTypes()).containsExactly("READ");
    }

    @Test
    void removePendingType_WhenRecordWithoutPendingTypes_ThenNoError() {
        saved("REQ-PEND-004");

        dao.removePendingType("REQ-PEND-004", EventType.READ);

        assertThat(dao.findById("REQ-PEND-004").orElseThrow().getPendingTypes()).isNull();
    }

    @Test
    void saveSentToIo_WhenEventListAbsent_ThenWritesAllFieldsAndCreatesEventList() {
        savedWithOldUpdatedAt("REQ-SENT-001");

        dao.saveSentToIo("REQ-SENT-001", "IO-MSG-SENT-001", OutcomeSource.WEBHOOK, event(EventType.SENT_TO_IO));

        IOConnectorRequestEntity fromDb = dao.findById("REQ-SENT-001").orElseThrow();
        assertThat(fromDb.getIoMessageId()).isEqualTo("IO-MSG-SENT-001");
        assertThat(fromDb.getStatus()).isEqualTo("SENT_TO_IO");
        assertThat(fromDb.getOutcomeSource()).isEqualTo("WEBHOOK");
        assertThat(fromDb.getUpdatedAt()).isNotEqualTo("2020-01-01T00:00:00Z");
        assertThat(fromDb.getEventList()).hasSize(1);
        assertThat(fromDb.getEventList().get(0).getStatus()).isEqualTo("SENT_TO_IO");
        assertThat(fromDb.getEventList().get(0).getEventDate()).isNotNull();
    }

    @Test
    void saveSentToIo_WhenPollingSource_ThenPersistsPolling() {
        saved("REQ-SENT-002");

        dao.saveSentToIo("REQ-SENT-002", "IO-MSG-SENT-002", OutcomeSource.POLLING, event(EventType.SENT_TO_IO));

        assertThat(dao.findById("REQ-SENT-002").orElseThrow().getOutcomeSource()).isEqualTo("POLLING");
    }

    @Test
    void saveSentToIo_WhenEventListExists_ThenKeepsPreviousEventsAndAppends() {
        IOConnectorRequestEntity entity = buildEntity("REQ-SENT-003");
        entity.setEventList(List.of(event(EventType.ACCEPTED)));
        dao.save(entity);

        dao.saveSentToIo("REQ-SENT-003", "IO-MSG-SENT-003", OutcomeSource.WEBHOOK, event(EventType.SENT_TO_IO));

        assertThat(dao.findById("REQ-SENT-003").orElseThrow().getEventList())
                .extracting(IOConnectorRequestEntity.Event::getStatus)
                .containsExactly("ACCEPTED", "SENT_TO_IO");
    }

    @Test
    void saveSentToIo_WhenRecordHasSetsAndRank_ThenDoesNotTouchThem() {
        saved("REQ-SENT-004");
        dao.acquireType("REQ-SENT-004", EventType.READ, event(EventType.READ), true);
        dao.raiseStatus("REQ-SENT-004", EventType.READ);

        dao.saveSentToIo("REQ-SENT-004", "IO-MSG-SENT-004", OutcomeSource.WEBHOOK, event(EventType.SENT_TO_IO));

        IOConnectorRequestEntity fromDb = dao.findById("REQ-SENT-004").orElseThrow();
        assertThat(fromDb.getReachedTypes()).containsExactly("READ");
        assertThat(fromDb.getPendingTypes()).containsExactly("READ");
        assertThat(fromDb.getStatusRank()).isEqualTo(EventType.READ.getProgressionRank());
        assertThat(fromDb.getIun()).isEqualTo("IUN-001");
        assertThat(fromDb.getEventList()).hasSize(2);
    }

    @Test
    void closeWithStatus_WhenEventListAbsent_ThenWritesStatusUpdatedAtAndCreatesEventList() {
        savedWithOldUpdatedAt("REQ-CLOSE-001");

        dao.closeWithStatus("REQ-CLOSE-001", EventType.FAILED_TO_SEND, event(EventType.FAILED_TO_SEND));

        IOConnectorRequestEntity fromDb = dao.findById("REQ-CLOSE-001").orElseThrow();
        assertThat(fromDb.getStatus()).isEqualTo("FAILED_TO_SEND");
        assertThat(fromDb.getUpdatedAt()).isNotEqualTo("2020-01-01T00:00:00Z");
        assertThat(fromDb.getEventList()).hasSize(1);
        assertThat(fromDb.getEventList().get(0).getStatus()).isEqualTo("FAILED_TO_SEND");
        assertThat(fromDb.getEventList().get(0).getEventDate()).isNotNull();
        assertThat(fromDb.getIoMessageId()).isNull();
        assertThat(fromDb.getOutcomeSource()).isNull();
    }

    @Test
    void closeWithStatus_WhenEventListExists_ThenKeepsPreviousEventsAndAppends() {
        IOConnectorRequestEntity entity = buildEntity("REQ-CLOSE-002");
        entity.setEventList(List.of(event(EventType.ACCEPTED)));
        dao.save(entity);

        dao.closeWithStatus("REQ-CLOSE-002", EventType.SENDER_NOT_ALLOWED, event(EventType.SENDER_NOT_ALLOWED));

        IOConnectorRequestEntity fromDb = dao.findById("REQ-CLOSE-002").orElseThrow();
        assertThat(fromDb.getStatus()).isEqualTo("SENDER_NOT_ALLOWED");
        assertThat(fromDb.getEventList())
                .extracting(IOConnectorRequestEntity.Event::getStatus)
                .containsExactly("ACCEPTED", "SENDER_NOT_ALLOWED");
    }

    @Test
    void closeWithStatus_WhenRecordHasSetsAndRank_ThenDoesNotTouchThem() {
        saved("REQ-CLOSE-003");
        dao.acquireType("REQ-CLOSE-003", EventType.READ, event(EventType.READ), true);
        dao.raiseStatus("REQ-CLOSE-003", EventType.READ);

        dao.closeWithStatus("REQ-CLOSE-003", EventType.ATTACHMENTS_VALIDATION_FAILED,
                event(EventType.ATTACHMENTS_VALIDATION_FAILED));

        IOConnectorRequestEntity fromDb = dao.findById("REQ-CLOSE-003").orElseThrow();
        assertThat(fromDb.getReachedTypes()).containsExactly("READ");
        assertThat(fromDb.getPendingTypes()).containsExactly("READ");
        assertThat(fromDb.getStatusRank()).isEqualTo(EventType.READ.getProgressionRank());
        assertThat(fromDb.getIun()).isEqualTo("IUN-001");
        assertThat(fromDb.getEventList()).hasSize(2);
    }

    @Test
    void saveSentToIo_WhenIoMessageIdAbsent_ThenReturnsTrue() {
        saved("REQ-SENT-005");

        boolean written = dao.saveSentToIo("REQ-SENT-005", "IO-MSG-SENT-005", OutcomeSource.POLLING, event(EventType.SENT_TO_IO));

        assertThat(written).isTrue();
    }

    @Test
    void saveSentToIo_WhenIoMessageIdAlreadyPresent_ThenReturnsFalseAndLeavesRecordUnchanged() {
        saved("REQ-SENT-006");
        dao.saveSentToIo("REQ-SENT-006", "IO-MSG-FIRST", OutcomeSource.WEBHOOK, event(EventType.SENT_TO_IO));
        IOConnectorRequestEntity before = dao.findById("REQ-SENT-006").orElseThrow();

        boolean written = dao.saveSentToIo("REQ-SENT-006", "IO-MSG-SECOND", OutcomeSource.POLLING, event(EventType.SENT_TO_IO));

        assertThat(written).isFalse();
        assertThat(dao.findById("REQ-SENT-006").orElseThrow()).isEqualTo(before);
    }

    @Test
    void closeWithStatus_WhenIoMessageIdAbsent_ThenReturnsTrue() {
        saved("REQ-CLOSE-004");

        boolean written = dao.closeWithStatus("REQ-CLOSE-004", EventType.FAILED_TO_SEND, event(EventType.FAILED_TO_SEND));

        assertThat(written).isTrue();
    }

    @Test
    void closeWithStatus_WhenIoMessageIdAlreadyPresent_ThenReturnsFalseAndLeavesRecordUnchanged() {
        saved("REQ-CLOSE-005");
        dao.saveSentToIo("REQ-CLOSE-005", "IO-MSG-CLOSE-005", OutcomeSource.WEBHOOK, event(EventType.SENT_TO_IO));
        IOConnectorRequestEntity before = dao.findById("REQ-CLOSE-005").orElseThrow();

        boolean written = dao.closeWithStatus("REQ-CLOSE-005", EventType.FAILED_TO_SEND, event(EventType.FAILED_TO_SEND));

        assertThat(written).isFalse();
        assertThat(dao.findById("REQ-CLOSE-005").orElseThrow()).isEqualTo(before);
    }
}
