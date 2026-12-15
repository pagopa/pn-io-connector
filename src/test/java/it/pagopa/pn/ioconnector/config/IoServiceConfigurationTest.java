package it.pagopa.pn.ioconnector.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IoServiceConfigurationTest {

    private final ObjectMapper objectMapper = Jackson2ObjectMapperBuilder.json().build();

    private IoServiceConfiguration parse(String webhookEnabledEntry) throws Exception {
        return objectMapper.readValue(
                "{\"configurationId\":\"C\",\"organizationFiscalCode\":\"1\"" + webhookEnabledEntry + "}",
                IoServiceConfiguration.class);
    }

    @Test
    void webhookEnabled_absent_isFalse() throws Exception {
        assertThat(parse("").webhookEnabled()).isFalse();
    }

    @Test
    void webhookEnabled_booleanValues_areKept() throws Exception {
        assertThat(parse(",\"webhookEnabled\":true").webhookEnabled()).isTrue();
        assertThat(parse(",\"webhookEnabled\":false").webhookEnabled()).isFalse();
    }

    @Test
    void webhookEnabled_unknownExtraField_isIgnored() throws Exception {
        assertThat(parse(",\"webhookEnabled\":true,\"extra\":1").webhookEnabled()).isTrue();
    }

    @Test
    void webhookEnabled_null_isFalse() throws Exception {
        assertThat(parse(",\"webhookEnabled\":null").webhookEnabled()).isFalse();
    }

    @Test
    void webhookEnabled_stringTrue_isCoercedToTrue() throws Exception {
        assertThat(parse(",\"webhookEnabled\":\"true\"").webhookEnabled()).isTrue();
    }

    @Test
    void webhookEnabled_numberOne_isCoercedToTrue() throws Exception {
        assertThat(parse(",\"webhookEnabled\":1").webhookEnabled()).isTrue();
    }

    @Test
    void webhookEnabled_stringYes_isRejected() {
        assertThatThrownBy(() -> parse(",\"webhookEnabled\":\"yes\""))
                .isInstanceOf(InvalidFormatException.class);
    }
}
