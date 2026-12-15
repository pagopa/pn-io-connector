package it.pagopa.pn.ioconnector.config;

import it.pagopa.pn.commons.exceptions.PnInternalException;
import it.pagopa.pn.ioconnector.exceptions.PnIoConnectorExceptionCodes;
import it.pagopa.pn.ioconnector.utils.LogEventCaptor;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class IoServiceConfigurationResolverTest {

    private static final String SECRET = "whsec_ZmFrZS1zZWNyZXQ=";

    private static IoServiceConfigurationResolver resolverFor(Map<String, IoServiceConfiguration> configurations) {
        return resolverFor(configurations, Map.of());
    }

    private static IoServiceConfigurationResolver resolverFor(Map<String, IoServiceConfiguration> configurations,
                                                              Map<String, List<String>> secrets) {
        IoServiceConfigurationCache cache = mock(IoServiceConfigurationCache.class);
        when(cache.getServiceConfigurations()).thenReturn(configurations);
        when(cache.getWebhookSecrets()).thenReturn(new IoWebhookSecrets(secrets));
        return new IoServiceConfigurationResolver(cache);
    }

    private static IoServiceConfiguration configuration(boolean webhookEnabled) {
        return new IoServiceConfiguration("CONF-001", "12345678910", webhookEnabled);
    }

    @Test
    void getConfiguration_returnsBothFields() {
        IoServiceConfigurationResolver resolver = resolverFor(Map.of("SVC-001", configuration(false)));

        IoServiceConfiguration configuration = resolver.getConfiguration("SVC-001");

        assertThat(configuration.configurationId()).isEqualTo("CONF-001");
        assertThat(configuration.organizationFiscalCode()).isEqualTo("12345678910");
        assertThat(resolver.getConfigurationId("SVC-001")).isEqualTo("CONF-001");
    }

    @Test
    void getOrganizationFiscalCode_returnsValue() {
        IoServiceConfigurationResolver resolver = resolverFor(Map.of("SVC-001", configuration(false)));

        assertThat(resolver.getOrganizationFiscalCode("SVC-001")).isEqualTo("12345678910");
    }

    @Test
    void getOrganizationFiscalCode_throwsWhenOrganizationFiscalCodeIsNull() {
        IoServiceConfigurationResolver resolver = resolverFor(Map.of("SVC-001", new IoServiceConfiguration("CONF-001", null, false)));

        assertThatThrownBy(() -> resolver.getOrganizationFiscalCode("SVC-001"))
                .isInstanceOfSatisfying(PnInternalException.class, e -> {
                    assertThat(e.getProblem().getDetail()).contains("SVC-001");
                    assertThat(e.getProblem().getErrors().get(0).getCode())
                            .isEqualTo(PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_MISSING_ORGANIZATION_FISCAL_CODE);
                });
    }

    @Test
    void getOrganizationFiscalCode_throwsWhenOrganizationFiscalCodeIsBlank() {
        IoServiceConfigurationResolver resolver = resolverFor(Map.of("SVC-001", new IoServiceConfiguration("CONF-001", "  ", false)));

        assertThatThrownBy(() -> resolver.getOrganizationFiscalCode("SVC-001"))
                .isInstanceOfSatisfying(PnInternalException.class, e ->
                        assertThat(e.getProblem().getErrors().get(0).getCode())
                                .isEqualTo(PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_MISSING_ORGANIZATION_FISCAL_CODE));
    }

    @Test
    void getOrganizationFiscalCode_throwsWhenServiceIdIsNotMapped() {
        IoServiceConfigurationResolver resolver = resolverFor(Map.of());

        assertThatThrownBy(() -> resolver.getOrganizationFiscalCode("SVC-999"))
                .isInstanceOfSatisfying(PnInternalException.class, e ->
                        assertThat(e.getProblem().getErrors().get(0).getCode())
                                .isEqualTo(PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_SERVICE_NOT_CONFIGURED));
    }

    @Test
    void getConfiguration_throwsWhenServiceIdIsNotMapped() {
        IoServiceConfigurationResolver resolver = resolverFor(Map.of("SVC-001", configuration(false)));

        assertThatThrownBy(() -> resolver.getConfiguration("SVC-999"))
                .isInstanceOfSatisfying(PnInternalException.class, e -> {
                    assertThat(e.getProblem().getDetail()).contains("SVC-999");
                    assertThat(e.getProblem().getErrors().get(0).getCode())
                            .isEqualTo(PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_SERVICE_NOT_CONFIGURED);
                });
    }

    @Test
    void getConfigurationId_throwsWhenConfigurationIdIsBlank() {
        IoServiceConfigurationResolver resolver = resolverFor(Map.of("SVC-001", new IoServiceConfiguration("  ", "12345678910", false)));

        assertThatThrownBy(() -> resolver.getConfigurationId("SVC-001"))
                .isInstanceOfSatisfying(PnInternalException.class, e ->
                        assertThat(e.getProblem().getErrors().get(0).getCode())
                                .isEqualTo(PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_MISSING_IO_CONFIGURATION_ID));
    }

    @Test
    void getConfigurationId_throwsWhenEntryIsNull() {
        Map<String, IoServiceConfiguration> configurations = new HashMap<>();
        configurations.put("SVC-001", null);
        IoServiceConfigurationResolver resolver = resolverFor(configurations);

        assertThatThrownBy(() -> resolver.getConfigurationId("SVC-001"))
                .isInstanceOf(PnInternalException.class);
    }

    @Test
    void isServiceConfigured_serviceInParameter_returnsTrueRegardlessOfFlagAndSecrets() {
        IoServiceConfigurationResolver resolver = resolverFor(Map.of(
                "SVC-OFF", configuration(false),
                "SVC-ON", configuration(true)));

        assertThat(resolver.isServiceConfigured("SVC-OFF")).isTrue();
        assertThat(resolver.isServiceConfigured("SVC-ON")).isTrue();
    }

    @Test
    void isServiceConfigured_serviceNotInParameter_returnsFalseEvenWithSecrets() {
        IoServiceConfigurationResolver resolver = resolverFor(
                Map.of("SVC-001", configuration(true)), Map.of("SVC-999", List.of(SECRET)));

        assertThat(resolver.isServiceConfigured("SVC-999")).isFalse();
    }

    @Test
    void isServiceConfigured_entryIsNull_returnsFalse() {
        Map<String, IoServiceConfiguration> configurations = new HashMap<>();
        configurations.put("SVC-001", null);
        IoServiceConfigurationResolver resolver = resolverFor(configurations);

        assertThat(resolver.isServiceConfigured("SVC-001")).isFalse();
    }

    @Test
    void getWebhookState_serviceNotConfigured_returnsNotConfigured() {
        IoServiceConfigurationResolver resolver = resolverFor(Map.of(), Map.of("SVC-999", List.of(SECRET)));

        assertThat(resolver.getWebhookState("SVC-999")).isEqualTo(IoWebhookServiceState.NOT_CONFIGURED);
    }

    @Test
    void getWebhookState_flagOffNoSecretsOrEmptyList_returnsNotConfigured() {
        IoServiceConfigurationResolver withoutEntry = resolverFor(Map.of("SVC-001", configuration(false)));
        IoServiceConfigurationResolver withEmptyList = resolverFor(
                Map.of("SVC-001", configuration(false)), Map.of("SVC-001", List.of()));

        assertThat(withoutEntry.getWebhookState("SVC-001")).isEqualTo(IoWebhookServiceState.NOT_CONFIGURED);
        assertThat(withEmptyList.getWebhookState("SVC-001")).isEqualTo(IoWebhookServiceState.NOT_CONFIGURED);
    }

    @Test
    void getWebhookState_flagOffWithSecrets_returnsRegisteredInactive() {
        IoServiceConfigurationResolver resolver = resolverFor(
                Map.of("SVC-001", configuration(false)), Map.of("SVC-001", List.of(SECRET)));

        assertThat(resolver.getWebhookState("SVC-001")).isEqualTo(IoWebhookServiceState.REGISTERED_INACTIVE);
    }

    @Test
    void getWebhookState_flagOnWithSecrets_returnsActive() {
        IoServiceConfigurationResolver resolver = resolverFor(
                Map.of("SVC-001", configuration(true)), Map.of("SVC-001", List.of(SECRET)));

        assertThat(resolver.getWebhookState("SVC-001")).isEqualTo(IoWebhookServiceState.ACTIVE);
    }

    @Test
    void getWebhookState_flagOnNoSecrets_returnsMisconfiguredAndLogsFatal() {
        IoServiceConfigurationResolver resolver = resolverFor(Map.of("SVC-001", configuration(true)));

        try (LogEventCaptor captor = LogEventCaptor.attachTo(IoServiceConfigurationResolver.class)) {
            assertThat(resolver.getWebhookState("SVC-001")).isEqualTo(IoWebhookServiceState.MISCONFIGURED);
            assertThat(captor.hasFatalEvent("SVC-001")).isTrue();
        }
    }

    @Test
    void getWebhookState_flagOnEmptySecretList_returnsMisconfigured() {
        IoServiceConfigurationResolver resolver = resolverFor(
                Map.of("SVC-001", configuration(true)), Map.of("SVC-001", List.of()));

        assertThat(resolver.getWebhookState("SVC-001")).isEqualTo(IoWebhookServiceState.MISCONFIGURED);
    }

    @Test
    void getWebhookState_misconfiguredService_logsFatalWithoutSecretsOfOtherServices() {
        IoServiceConfigurationResolver resolver = resolverFor(
                Map.of("SVC-001", configuration(true), "SVC-002", configuration(true)),
                Map.of("SVC-001", List.of(SECRET)));

        try (LogEventCaptor captor = LogEventCaptor.attachToAllApplicationLoggers()) {
            assertThat(resolver.getWebhookState("SVC-001")).isEqualTo(IoWebhookServiceState.ACTIVE);
            assertThat(resolver.getWebhookState("SVC-002")).isEqualTo(IoWebhookServiceState.MISCONFIGURED);

            assertThat(captor.countFatalEvents("SVC-002")).isEqualTo(1);
            assertThat(captor.anyEventContains(SECRET)).isFalse();
        }
    }

    @Test
    void getWebhookSecrets_returnsSecretsOfTheServiceAsIs() {
        IoServiceConfigurationResolver resolver = resolverFor(
                Map.of("SVC-001", configuration(true)), Map.of("SVC-001", List.of(SECRET, SECRET + "2")));

        assertThat(resolver.getWebhookSecrets("SVC-001")).containsExactly(SECRET, SECRET + "2");
    }

    @Test
    void getWebhookSecrets_serviceWithoutSecrets_returnsEmptyList() {
        IoServiceConfigurationResolver resolver = resolverFor(Map.of("SVC-001", configuration(true)));

        assertThat(resolver.getWebhookSecrets("SVC-001")).isEmpty();
        assertThat(resolver.getWebhookSecrets("SVC-999")).isEmpty();
    }
}
