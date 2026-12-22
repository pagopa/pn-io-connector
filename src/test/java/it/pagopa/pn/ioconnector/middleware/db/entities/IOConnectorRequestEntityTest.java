package it.pagopa.pn.ioconnector.middleware.db.entities;

import it.pagopa.pn.ioconnector.model.OutcomeSource;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.enhanced.dynamodb.TableSchema;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IOConnectorRequestEntityTest {

    private final TableSchema<IOConnectorRequestEntity> schema = TableSchema.fromBean(IOConnectorRequestEntity.class);

    @Test
    void toString_excludesSubjectAndMarkdown() {
        IOConnectorRequestEntity entity = IOConnectorRequestEntity.builder()
                .requestId("REQ-001")
                .iun("IUN-001")
                .subject("Sensitive subject")
                .markdown("Sensitive markdown body")
                .build();

        assertThat(entity.toString())
                .doesNotContain("Sensitive subject")
                .doesNotContain("Sensitive markdown body")
                .contains("REQ-001");
    }

    @Test
    void itemToMap_newAttributes_mappedAsSetNumberString() {
        IOConnectorRequestEntity entity = IOConnectorRequestEntity.builder()
                .requestId("REQ-001")
                .reachedTypes(Set.of("DELIVERED_TO_USER", "READ"))
                .pendingTypes(Set.of("READ"))
                .statusRank(40)
                .outcomeSource("WEBHOOK")
                .build();

        Map<String, AttributeValue> item = schema.itemToMap(entity, true);

        assertThat(item.get("reachedTypes").hasSs()).isTrue();
        assertThat(item.get("reachedTypes").ss()).containsExactlyInAnyOrder("DELIVERED_TO_USER", "READ");
        assertThat(item.get("pendingTypes").ss()).containsExactly("READ");
        assertThat(item.get("statusRank").n()).isEqualTo("40");
        assertThat(item.get("outcomeSource").s()).isEqualTo("WEBHOOK");
    }

    @Test
    void itemToMap_nullNewAttributes_notWritten() {
        IOConnectorRequestEntity entity = IOConnectorRequestEntity.builder()
                .requestId("REQ-001")
                .build();

        Map<String, AttributeValue> item = schema.itemToMap(entity, true);

        assertThat(item).doesNotContainKeys("reachedTypes", "pendingTypes", "statusRank", "outcomeSource");
    }

    @Test
    void mapToItem_newAttributes_readBack() {
        Map<String, AttributeValue> item = Map.of(
                "requestId", AttributeValue.builder().s("REQ-001").build(),
                "reachedTypes", AttributeValue.builder().ss("DELIVERED_TO_USER").build(),
                "pendingTypes", AttributeValue.builder().ss("DELIVERED_TO_USER").build(),
                "statusRank", AttributeValue.builder().n("30").build(),
                "outcomeSource", AttributeValue.builder().s("WEBHOOK").build());

        IOConnectorRequestEntity entity = schema.mapToItem(item);

        assertThat(entity.getReachedTypes()).containsExactly("DELIVERED_TO_USER");
        assertThat(entity.getPendingTypes()).containsExactly("DELIVERED_TO_USER");
        assertThat(entity.getStatusRank()).isEqualTo(30);
        assertThat(entity.getOutcomeSource()).isEqualTo("WEBHOOK");
    }

    @Test
    void mapToItem_legacyRecordWithoutNewAttributes_readWithNullSets() {
        Map<String, AttributeValue> item = Map.of(
                "requestId", AttributeValue.builder().s("REQ-001").build(),
                "status", AttributeValue.builder().s("SENT_TO_IO").build());

        IOConnectorRequestEntity entity = schema.mapToItem(item);

        assertThat(entity.getReachedTypes()).isNull();
        assertThat(entity.getPendingTypes()).isNull();
        assertThat(entity.getStatusRank()).isNull();
        assertThat(entity.getOutcomeSource()).isNull();
    }

    @Test
    void mapToItem_legacyPaidRecord_readWithoutError() {
        Map<String, AttributeValue> item = Map.of(
                "requestId", AttributeValue.builder().s("REQ-001").build(),
                "status", AttributeValue.builder().s("PAID").build(),
                "eventList", AttributeValue.builder().l(
                        AttributeValue.builder().m(Map.of(
                                "eventDate", AttributeValue.builder().s("2026-06-26T10:15:30Z").build(),
                                "status", AttributeValue.builder().s("PAID").build())).build()).build());

        IOConnectorRequestEntity entity = schema.mapToItem(item);

        assertThat(entity.getStatus()).isEqualTo("PAID");
        assertThat(entity.getEventList()).extracting(IOConnectorRequestEntity.Event::getStatus).isEqualTo(List.of("PAID"));
    }

    @Test
    void effectiveOutcomeSource_whenAbsent_returnsPolling() {
        IOConnectorRequestEntity entity = IOConnectorRequestEntity.builder().requestId("REQ-001").build();

        assertThat(entity.effectiveOutcomeSource()).isEqualTo(OutcomeSource.POLLING);
    }

    @Test
    void effectiveOutcomeSource_whenWebhook_returnsWebhook() {
        IOConnectorRequestEntity entity = IOConnectorRequestEntity.builder().outcomeSource("WEBHOOK").build();

        assertThat(entity.effectiveOutcomeSource()).isEqualTo(OutcomeSource.WEBHOOK);
    }

    @Test
    void effectiveOutcomeSource_whenPolling_returnsPolling() {
        IOConnectorRequestEntity entity = IOConnectorRequestEntity.builder().outcomeSource("POLLING").build();

        assertThat(entity.effectiveOutcomeSource()).isEqualTo(OutcomeSource.POLLING);
    }

    @Test
    void effectiveOutcomeSource_whenUnknownValue_throwsIllegalArgumentException() {
        IOConnectorRequestEntity entity = IOConnectorRequestEntity.builder().outcomeSource("UNKNOWN").build();

        assertThatThrownBy(entity::effectiveOutcomeSource).isInstanceOf(IllegalArgumentException.class);
    }
}
