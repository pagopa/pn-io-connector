package it.pagopa.pn.ioconnector.middleware.db.entities;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class IOConnectorRequestEntityTest {

    @Test
    void toString_containsRequestIdAndMessageId() {
        IOConnectorRequestEntity entity = IOConnectorRequestEntity.builder()
                .requestId("REQ-001")
                .iun("IUN-001")
                .messageId("MSG-001")
                .build();

        assertThat(entity.toString())
                .contains("REQ-001")
                .contains("MSG-001");
    }
}
