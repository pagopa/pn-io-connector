package it.pagopa.pn.ioconnector.config;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class IoWebhookSecretsTest {

    @Test
    void getSecrets_oneSecret_returnsItAsIs() {
        IoWebhookSecrets secrets = new IoWebhookSecrets(Map.of("SVC-001", List.of("whsec_AAAA")));

        assertThat(secrets.getSecrets("SVC-001")).containsExactly("whsec_AAAA");
    }

    @Test
    void getSecrets_twoSecrets_returnsBothInOrder() {
        IoWebhookSecrets secrets = new IoWebhookSecrets(Map.of("SVC-001", List.of("whsec_AAAA", "whsec_BBBB")));

        assertThat(secrets.getSecrets("SVC-001")).containsExactly("whsec_AAAA", "whsec_BBBB");
    }

    @Test
    void getSecrets_serviceIdNotPresent_returnsEmptyList() {
        IoWebhookSecrets secrets = new IoWebhookSecrets(Map.of("SVC-001", List.of("whsec_AAAA")));

        assertThat(secrets.getSecrets("SVC-999")).isEmpty();
    }

    @Test
    void getSecrets_emptyList_returnsEmptyList() {
        IoWebhookSecrets secrets = new IoWebhookSecrets(Map.of("SVC-001", List.of()));

        assertThat(secrets.getSecrets("SVC-001")).isEmpty();
    }

    @Test
    void getSecrets_emptyMap_returnsEmptyList() {
        assertThat(new IoWebhookSecrets(Map.of()).getSecrets("SVC-001")).isEmpty();
    }

    @Test
    void toString_doesNotExposeSecretsOrServiceIds() {
        IoWebhookSecrets secrets = new IoWebhookSecrets(Map.of("SVC-001", List.of("whsec_AAAA", "whsec_BBBB")));

        String text = secrets.toString();

        assertThat(text).doesNotContain("whsec_AAAA").doesNotContain("whsec_BBBB").doesNotContain("SVC-001");
    }
}
