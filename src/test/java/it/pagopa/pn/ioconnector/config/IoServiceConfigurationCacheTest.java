package it.pagopa.pn.ioconnector.config;

import ch.qos.logback.classic.Level;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.pagopa.pn.commons.exceptions.PnInternalException;
import it.pagopa.pn.ioconnector.exceptions.PnIoConnectorExceptionCodes;
import it.pagopa.pn.ioconnector.utils.LogEventCaptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueResponse;
import software.amazon.awssdk.services.secretsmanager.model.ResourceNotFoundException;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetParameterRequest;
import software.amazon.awssdk.services.ssm.model.GetParameterResponse;
import software.amazon.awssdk.services.ssm.model.Parameter;
import software.amazon.awssdk.services.ssm.model.ParameterNotFoundException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IoServiceConfigurationCacheTest {

    private static final String SECRET_NAME = "Pn-IO-Connector-Webhook-Secrets";
    private static final String PARAMETER_NAME = "IoConnectorServiceConfiguration";
    private static final String SECRET_A = secret((byte) 1);
    private static final String SECRET_B = secret((byte) 2);
    private static final String PARAMETER_V1 =
            "{\"SVC-001\":{\"configurationId\":\"CONF-001\",\"organizationFiscalCode\":\"12345678910\"}}";
    private static final String PARAMETER_V2 =
            "{\"SVC-001\":{\"configurationId\":\"CONF-002\",\"organizationFiscalCode\":\"12345678910\",\"webhookEnabled\":true}}";

    @Mock private SecretsManagerClient secretsManagerClient;
    @Mock private SsmClient ssmClient;

    private final ObjectMapper objectMapper = Jackson2ObjectMapperBuilder.json().build();
    private MutableClock clock;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-12-10T10:00:00Z"));
    }

    private IoServiceConfigurationCache newCache() {
        return new IoServiceConfigurationCache(secretsManagerClient, ssmClient, objectMapper,
                SECRET_NAME, PARAMETER_NAME, clock);
    }

    private static String secret(byte fill) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, fill);
        return "whsec_" + Base64.getEncoder().encodeToString(bytes);
    }

    private static String secretsJson(String... secrets) {
        return "{\"SVC-001\":[" + String.join(",", Arrays.stream(secrets).map(s -> "\"" + s + "\"").toList()) + "]}";
    }

    private static GetSecretValueResponse secretResponse(String value) {
        return GetSecretValueResponse.builder().secretString(value).build();
    }

    private static GetParameterResponse parameterResponse(String value) {
        return GetParameterResponse.builder()
                .parameter(Parameter.builder().name(PARAMETER_NAME).value(value).build())
                .build();
    }

    private void stubSecret(String first, String... others) {
        var stubbing = when(secretsManagerClient.getSecretValue(any(GetSecretValueRequest.class)))
                .thenReturn(secretResponse(first));
        for (String other : others) {
            stubbing = stubbing.thenReturn(secretResponse(other));
        }
    }

    private void stubParameter(String first, String... others) {
        var stubbing = when(ssmClient.getParameter(any(GetParameterRequest.class)))
                .thenReturn(parameterResponse(first));
        for (String other : others) {
            stubbing = stubbing.thenReturn(parameterResponse(other));
        }
    }

    private static void assertNoValueInChain(Throwable throwable, String value) {
        for (Throwable current = throwable; current != null; current = current.getCause()) {
            assertThat(String.valueOf(current.getMessage())).doesNotContain(value);
            if (current instanceof PnInternalException pnException) {
                assertThat(pnException.getProblem().getDetail()).doesNotContain(value);
            }
        }
    }

    @Test
    void startup_validSecretAndParameter_loadsBoth() {
        stubSecret(secretsJson(SECRET_A));
        stubParameter(PARAMETER_V1);

        IoServiceConfigurationCache cache = newCache();

        assertThat(cache.getWebhookSecrets().getSecrets("SVC-001")).containsExactly(SECRET_A);
        assertThat(cache.getServiceConfigurations().get("SVC-001"))
                .isEqualTo(new IoServiceConfiguration("CONF-001", "12345678910", false));
    }

    @Test
    void startup_emptyObjectSecret_isValid() {
        stubSecret("{}");
        stubParameter(PARAMETER_V1);

        IoServiceConfigurationCache cache = newCache();

        assertThat(cache.getWebhookSecrets().getSecrets("SVC-001")).isEmpty();
    }

    @Test
    void startup_secretUnreadable_failsFast() {
        when(secretsManagerClient.getSecretValue(any(GetSecretValueRequest.class)))
                .thenThrow(ResourceNotFoundException.builder().message("not found").build());

        assertThatThrownBy(this::newCache)
                .isInstanceOfSatisfying(PnInternalException.class, e -> {
                    assertThat(e.getProblem().getDetail()).contains(SECRET_NAME);
                    assertThat(e.getProblem().getErrors().get(0).getCode())
                            .isEqualTo(PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_SECRETSMANAGER_ERROR);
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"SVC-001\": ", "[]", "\"text\"", "null", ""})
    void startup_secretNotAJsonObject_failsFast(String secretString) {
        stubSecret(secretString);

        assertThatThrownBy(this::newCache)
                .isInstanceOfSatisfying(PnInternalException.class, e -> {
                    assertThat(e.getProblem().getDetail()).contains(SECRET_NAME);
                    assertThat(e.getProblem().getErrors().get(0).getCode())
                            .isEqualTo(PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_SECRETSMANAGER_ERROR);
                });
    }

    @Test
    void startup_parameterUnreadable_failsFast() {
        stubSecret("{}");
        when(ssmClient.getParameter(any(GetParameterRequest.class)))
                .thenThrow(ParameterNotFoundException.builder().message("not found").build());

        assertThatThrownBy(this::newCache)
                .isInstanceOfSatisfying(PnInternalException.class, e -> {
                    assertThat(e.getProblem().getDetail()).contains(PARAMETER_NAME);
                    assertThat(e.getProblem().getErrors().get(0).getCode())
                            .isEqualTo(PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_PARAMETERSTORE_ERROR);
                });
    }

    @Test
    void startup_parameterNotValidJson_failsFast() {
        stubSecret("{}");
        stubParameter("{\"SVC-001\": ");

        assertThatThrownBy(this::newCache)
                .isInstanceOfSatisfying(PnInternalException.class, e ->
                        assertThat(e.getProblem().getErrors().get(0).getCode())
                                .isEqualTo(PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_PARAMETERSTORE_ERROR));
    }

    @Test
    void startup_malformedSecretContainingValue_doesNotLeakValueInExceptionNorLogs() {
        stubSecret("{\"SVC-001\":whsec_LEAKCHECKVALUE}");

        try (LogEventCaptor captor = LogEventCaptor.attachToAllApplicationLoggers()) {
            assertThatThrownBy(this::newCache)
                    .isInstanceOfSatisfying(PnInternalException.class, e -> {
                        assertNoValueInChain(e, "LEAKCHECKVALUE");
                        assertThat(e.getCause()).isNull();
                        assertThat(e.getProblem().getDetail()).contains(SECRET_NAME);
                    });
            assertThat(captor.anyEventContains("LEAKCHECKVALUE")).isFalse();
        }
    }

    @Test
    void read_malformedSecretContainingValueAfterStartup_doesNotLeakValueInLogs() {
        stubSecret(secretsJson(SECRET_A), "{\"SVC-001\":whsec_LEAKCHECKVALUE}");
        stubParameter(PARAMETER_V1);
        IoServiceConfigurationCache cache = newCache();
        clock.advance(Duration.ofMinutes(6));

        try (LogEventCaptor captor = LogEventCaptor.attachToAllApplicationLoggers()) {
            assertThat(cache.getWebhookSecrets().getSecrets("SVC-001")).containsExactly(SECRET_A);
            assertThat(captor.countFatalEvents(SECRET_NAME)).isEqualTo(1);
            assertThat(captor.anyEventContains("LEAKCHECKVALUE")).isFalse();
            assertThat(captor.anyEventContains(SECRET_A)).isFalse();
        }
    }

    @Test
    void startup_logsResourceNameAndCountsOnly() {
        stubSecret("{\"SVC-001\":[\"" + SECRET_A + "\",\"" + SECRET_B + "\"],\"SVC-002\":[\"" + SECRET_A + "\"]}");
        stubParameter(PARAMETER_V1);

        try (LogEventCaptor captor = LogEventCaptor.attachToAllApplicationLoggers()) {
            newCache();

            assertThat(captor.hasEvent(Level.INFO, SECRET_NAME, "services: 2", "valid signing secrets: 3")).isTrue();
            assertThat(captor.hasEvent(Level.INFO, PARAMETER_NAME, "services: 1")).isTrue();
            assertThat(captor.anyEventContains(SECRET_A)).isFalse();
            assertThat(captor.anyEventContains(SECRET_B)).isFalse();
        }
    }

    @Test
    void read_successfulRefresh_logsResourceNameAndCountsOnly() {
        stubSecret(secretsJson(SECRET_A), secretsJson(SECRET_A, SECRET_B));
        stubParameter(PARAMETER_V1);
        IoServiceConfigurationCache cache = newCache();
        clock.advance(Duration.ofMinutes(6));

        try (LogEventCaptor captor = LogEventCaptor.attachToAllApplicationLoggers()) {
            cache.getWebhookSecrets();

            assertThat(captor.hasEvent(Level.INFO, SECRET_NAME, "services: 1", "valid signing secrets: 2")).isTrue();
            assertThat(captor.anyEventContains(SECRET_B)).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"SVC-001\":null}",
            "{\"SVC-001\":[\"\"]}",
            "{\"SVC-001\":[null]}",
            "{\"SVC-001\":[1]}",
            "{\"SVC-001\":[{\"a\":\"b\"}]}",
            "{\"SVC-001\":[\"whsec_\"]}",
            "{\"SVC-001\":[\"QUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUE=\"]}",
            "{\"SVC-001\":[\"whsec_%%%INVALIDBASE64%%%\"]}",
            "{\"SVC-001\":[\"whsec_QUFBQQ==\"]}",
            "{\"SVC-001\":[\"whsec_QUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQQ==\"]}",
            "{\"SVC-001\":\"whsec_QUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUE=\"}"
    })
    void startup_invalidSecrets_areDiscardedWithWarningWithoutValue(String secretString) {
        stubSecret(secretString);
        stubParameter(PARAMETER_V1);

        try (LogEventCaptor captor = LogEventCaptor.attachToAllApplicationLoggers()) {
            IoServiceConfigurationCache cache = newCache();

            assertThat(cache.getWebhookSecrets().getSecrets("SVC-001")).isEmpty();
            assertThat(captor.hasEvent(Level.WARN, SECRET_NAME, "SVC-001")).isTrue();
            assertThat(captor.anyEventContains("INVALIDBASE64")).isFalse();
            assertThat(captor.anyEventContains("QUFBQQ")).isFalse();
        }
    }

    @Test
    void startup_mixedValidAndInvalidSecrets_keepsOnlyValidInOrderAndWarnsWithIndex() {
        stubSecret("{\"SVC-001\":[\"" + SECRET_A + "\",\"whsec_%%%INVALIDBASE64%%%\",\"" + SECRET_B + "\"]}");
        stubParameter(PARAMETER_V1);

        try (LogEventCaptor captor = LogEventCaptor.attachToAllApplicationLoggers()) {
            IoServiceConfigurationCache cache = newCache();

            assertThat(cache.getWebhookSecrets().getSecrets("SVC-001")).containsExactly(SECRET_A, SECRET_B);
            assertThat(captor.hasEvent(Level.WARN, "SVC-001", "index: 1")).isTrue();
            assertThat(captor.countEvents(Level.WARN, "SVC-001")).isEqualTo(1);
            assertThat(captor.anyEventContains("INVALIDBASE64")).isFalse();
        }
    }

    @Test
    void read_invalidSecretsAfterRefresh_areDiscardedLikeAtStartup() {
        stubSecret(secretsJson(SECRET_A), secretsJson(SECRET_B, "whsec_"));
        stubParameter(PARAMETER_V1);
        IoServiceConfigurationCache cache = newCache();
        clock.advance(Duration.ofMinutes(6));

        assertThat(cache.getWebhookSecrets().getSecrets("SVC-001")).containsExactly(SECRET_B);
    }

    @Test
    void read_returnedCollectionsAreImmutable() {
        stubSecret(secretsJson(SECRET_A));
        stubParameter(PARAMETER_V1);
        IoServiceConfigurationCache cache = newCache();

        List<String> secrets = cache.getWebhookSecrets().getSecrets("SVC-001");

        assertThatThrownBy(() -> secrets.add(SECRET_B)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> cache.getWebhookSecrets().secretsByServiceId().put("X", List.of()))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> cache.getServiceConfigurations().put("X", null))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void read_beforeExpiration_doesNotReloadSecretNorParameter() {
        stubSecret(secretsJson(SECRET_A), secretsJson(SECRET_B));
        stubParameter(PARAMETER_V1, PARAMETER_V2);
        IoServiceConfigurationCache cache = newCache();

        clock.advance(Duration.ofMinutes(4).plusSeconds(59));

        assertThat(cache.getWebhookSecrets().getSecrets("SVC-001")).containsExactly(SECRET_A);
        assertThat(cache.getServiceConfigurations().get("SVC-001").configurationId()).isEqualTo("CONF-001");
        verify(secretsManagerClient, times(1)).getSecretValue(any(GetSecretValueRequest.class));
        verify(ssmClient, times(1)).getParameter(any(GetParameterRequest.class));
    }

    @Test
    void read_afterExpiration_newServiceRegistrationIsVisible() {
        stubSecret("{}", secretsJson(SECRET_A));
        stubParameter(PARAMETER_V1);
        IoServiceConfigurationCache cache = newCache();

        clock.advance(Duration.ofMinutes(5));

        assertThat(cache.getWebhookSecrets().getSecrets("SVC-001")).containsExactly(SECRET_A);
    }

    @Test
    void read_afterExpiration_secretRotationWithTwoSecretsIsVisible() {
        stubSecret(secretsJson(SECRET_A), secretsJson(SECRET_A, SECRET_B));
        stubParameter(PARAMETER_V1);
        IoServiceConfigurationCache cache = newCache();

        clock.advance(Duration.ofMinutes(5).plusSeconds(1));

        assertThat(cache.getWebhookSecrets().getSecrets("SVC-001")).containsExactly(SECRET_A, SECRET_B);
    }

    @Test
    void read_afterExpiration_changedParameterIsVisible() {
        stubSecret("{}");
        stubParameter(PARAMETER_V1, PARAMETER_V2);
        IoServiceConfigurationCache cache = newCache();

        clock.advance(Duration.ofMinutes(5).plusSeconds(1));

        IoServiceConfiguration configuration = cache.getServiceConfigurations().get("SVC-001");
        assertThat(configuration.configurationId()).isEqualTo("CONF-002");
        assertThat(configuration.webhookEnabled()).isTrue();
    }

    @Test
    void read_afterExpiration_reloadsOnlyOncePerExpiration() {
        stubSecret("{}", secretsJson(SECRET_A));
        stubParameter(PARAMETER_V1, PARAMETER_V2);
        IoServiceConfigurationCache cache = newCache();

        clock.advance(Duration.ofMinutes(6));
        cache.getWebhookSecrets();
        assertThat(cache.getWebhookSecrets().getSecrets("SVC-001")).containsExactly(SECRET_A);
        cache.getServiceConfigurations();
        assertThat(cache.getServiceConfigurations().get("SVC-001").configurationId()).isEqualTo("CONF-002");

        verify(secretsManagerClient, times(2)).getSecretValue(any(GetSecretValueRequest.class));
        verify(ssmClient, times(2)).getParameter(any(GetParameterRequest.class));
    }

    @Test
    void read_concurrentAccessAfterExpiration_loadsOnceAndOthersGetPreviousValueWithoutBlocking() throws Exception {
        CountDownLatch loading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        when(secretsManagerClient.getSecretValue(any(GetSecretValueRequest.class))).thenAnswer(invocation -> {
            if (calls.incrementAndGet() == 1) {
                return secretResponse(secretsJson(SECRET_A));
            }
            loading.countDown();
            release.await(10, TimeUnit.SECONDS);
            return secretResponse(secretsJson(SECRET_B));
        });
        stubParameter(PARAMETER_V1);
        IoServiceConfigurationCache cache = newCache();
        clock.advance(Duration.ofMinutes(6));
        ExecutorService executor = Executors.newFixedThreadPool(9);

        try {
            Future<List<String>> loader = executor.submit(() -> cache.getWebhookSecrets().getSecrets("SVC-001"));
            assertThat(loading.await(5, TimeUnit.SECONDS)).isTrue();
            List<Future<List<String>>> others = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                others.add(executor.submit(() -> cache.getWebhookSecrets().getSecrets("SVC-001")));
            }
            for (Future<List<String>> other : others) {
                assertThat(other.get(5, TimeUnit.SECONDS)).containsExactly(SECRET_A);
            }
            release.countDown();
            assertThat(loader.get(5, TimeUnit.SECONDS)).containsExactly(SECRET_B);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }

        assertThat(calls.get()).isEqualTo(2);
        assertThat(cache.getWebhookSecrets().getSecrets("SVC-001")).containsExactly(SECRET_B);
    }

    @Test
    void read_secretUnreadableAfterStartup_keepsLastValidValueAndLogsFatal() {
        when(secretsManagerClient.getSecretValue(any(GetSecretValueRequest.class)))
                .thenReturn(secretResponse(secretsJson(SECRET_A)))
                .thenThrow(ResourceNotFoundException.builder().message("boom").build());
        stubParameter(PARAMETER_V1);
        IoServiceConfigurationCache cache = newCache();
        clock.advance(Duration.ofMinutes(6));

        try (LogEventCaptor captor = LogEventCaptor.attachTo(IoServiceConfigurationCache.class)) {
            assertThat(cache.getWebhookSecrets().getSecrets("SVC-001")).containsExactly(SECRET_A);
            assertThat(captor.countFatalEvents(SECRET_NAME)).isEqualTo(1);
            assertThat(captor.anyEventContains(SECRET_A)).isFalse();
        }
    }

    @Test
    void read_secretNotValidJsonAfterStartup_keepsLastValidValueAndLogsFatal() {
        stubSecret(secretsJson(SECRET_A), "{\"SVC-001\":[\"" + SECRET_B + "\"");
        stubParameter(PARAMETER_V1);
        IoServiceConfigurationCache cache = newCache();
        clock.advance(Duration.ofMinutes(6));

        try (LogEventCaptor captor = LogEventCaptor.attachTo(IoServiceConfigurationCache.class)) {
            assertThat(cache.getWebhookSecrets().getSecrets("SVC-001")).containsExactly(SECRET_A);
            assertThat(captor.countFatalEvents(SECRET_NAME)).isEqualTo(1);
            assertThat(captor.anyEventContains(SECRET_A)).isFalse();
            assertThat(captor.anyEventContains(SECRET_B)).isFalse();
        }
    }

    @Test
    void read_parameterUnreadableAfterStartup_keepsLastValidValueAndLogsFatal() {
        stubSecret("{}");
        when(ssmClient.getParameter(any(GetParameterRequest.class)))
                .thenReturn(parameterResponse(PARAMETER_V1))
                .thenThrow(ParameterNotFoundException.builder().message("boom").build());
        IoServiceConfigurationCache cache = newCache();
        clock.advance(Duration.ofMinutes(6));

        try (LogEventCaptor captor = LogEventCaptor.attachTo(IoServiceConfigurationCache.class)) {
            assertThat(cache.getServiceConfigurations().get("SVC-001").configurationId()).isEqualTo("CONF-001");
            assertThat(captor.countFatalEvents(PARAMETER_NAME)).isEqualTo(1);
        }
    }

    @Test
    void read_parameterNotValidJsonAfterStartup_keepsLastValidValueAndLogsFatal() {
        stubSecret("{}");
        stubParameter(PARAMETER_V1, "{\"SVC-001\": ");
        IoServiceConfigurationCache cache = newCache();
        clock.advance(Duration.ofMinutes(6));

        try (LogEventCaptor captor = LogEventCaptor.attachTo(IoServiceConfigurationCache.class)) {
            assertThat(cache.getServiceConfigurations().get("SVC-001").configurationId()).isEqualTo("CONF-001");
            assertThat(captor.countFatalEvents(PARAMETER_NAME)).isEqualTo(1);
        }
    }

    @Test
    void read_afterFailedRefresh_doesNotRetryBeforeNextExpirationNorLogsFatalAgain() {
        when(secretsManagerClient.getSecretValue(any(GetSecretValueRequest.class)))
                .thenReturn(secretResponse("{}"))
                .thenThrow(ResourceNotFoundException.builder().message("boom").build())
                .thenReturn(secretResponse(secretsJson(SECRET_A)));
        stubParameter(PARAMETER_V1);
        IoServiceConfigurationCache cache = newCache();
        clock.advance(Duration.ofMinutes(6));

        try (LogEventCaptor captor = LogEventCaptor.attachTo(IoServiceConfigurationCache.class)) {
            assertThat(cache.getWebhookSecrets().getSecrets("SVC-001")).isEmpty();
            assertThat(cache.getWebhookSecrets().getSecrets("SVC-001")).isEmpty();
            clock.advance(Duration.ofMinutes(4).plusSeconds(59));
            assertThat(cache.getWebhookSecrets().getSecrets("SVC-001")).isEmpty();

            verify(secretsManagerClient, times(2)).getSecretValue(any(GetSecretValueRequest.class));
            assertThat(captor.countFatalEvents(SECRET_NAME)).isEqualTo(1);
        }
    }

    @Test
    void read_fiveMinutesAfterFailedRefresh_retriesAndPicksUpNewValue() {
        when(secretsManagerClient.getSecretValue(any(GetSecretValueRequest.class)))
                .thenReturn(secretResponse("{}"))
                .thenThrow(ResourceNotFoundException.builder().message("boom").build())
                .thenReturn(secretResponse(secretsJson(SECRET_A)));
        stubParameter(PARAMETER_V1);
        IoServiceConfigurationCache cache = newCache();
        clock.advance(Duration.ofMinutes(6));
        cache.getWebhookSecrets();

        clock.advance(Duration.ofMinutes(5));

        assertThat(cache.getWebhookSecrets().getSecrets("SVC-001")).containsExactly(SECRET_A);
        verify(secretsManagerClient, times(3)).getSecretValue(any(GetSecretValueRequest.class));
    }

    @Test
    void read_fiveMinutesAfterFailedRefresh_failingAgainLogsFatalAgain() {
        when(secretsManagerClient.getSecretValue(any(GetSecretValueRequest.class)))
                .thenReturn(secretResponse(secretsJson(SECRET_A)))
                .thenThrow(ResourceNotFoundException.builder().message("boom").build());
        stubParameter(PARAMETER_V1);
        IoServiceConfigurationCache cache = newCache();

        try (LogEventCaptor captor = LogEventCaptor.attachTo(IoServiceConfigurationCache.class)) {
            clock.advance(Duration.ofMinutes(6));
            cache.getWebhookSecrets();
            clock.advance(Duration.ofMinutes(5));
            assertThat(cache.getWebhookSecrets().getSecrets("SVC-001")).containsExactly(SECRET_A);

            verify(secretsManagerClient, times(3)).getSecretValue(any(GetSecretValueRequest.class));
            assertThat(captor.countFatalEvents(SECRET_NAME)).isEqualTo(2);
        }
    }

    @Test
    void read_afterFailedParameterRefresh_doesNotRetryBeforeNextExpiration() {
        stubSecret("{}");
        when(ssmClient.getParameter(any(GetParameterRequest.class)))
                .thenReturn(parameterResponse(PARAMETER_V1))
                .thenThrow(ParameterNotFoundException.builder().message("boom").build())
                .thenReturn(parameterResponse(PARAMETER_V2));
        IoServiceConfigurationCache cache = newCache();
        clock.advance(Duration.ofMinutes(6));
        cache.getServiceConfigurations();
        clock.advance(Duration.ofMinutes(4).plusSeconds(59));

        assertThat(cache.getServiceConfigurations().get("SVC-001").configurationId()).isEqualTo("CONF-001");
        verify(ssmClient, times(2)).getParameter(any(GetParameterRequest.class));
        clock.advance(Duration.ofSeconds(1));
        assertThat(cache.getServiceConfigurations().get("SVC-001").configurationId()).isEqualTo("CONF-002");
    }

    @Test
    void read_neverLogsSecretContent() {
        stubSecret(secretsJson(SECRET_A), secretsJson(SECRET_B));
        stubParameter(PARAMETER_V1);

        try (LogEventCaptor captor = LogEventCaptor.attachToAllApplicationLoggers()) {
            IoServiceConfigurationCache cache = newCache();
            clock.advance(Duration.ofMinutes(6));
            cache.getWebhookSecrets();

            assertThat(captor.hasEvent(Level.INFO, SECRET_NAME)).isTrue();
            assertThat(captor.anyEventContains(SECRET_A)).isFalse();
            assertThat(captor.anyEventContains(SECRET_B)).isFalse();
        }
    }

    @Test
    void resolver_afterExpiration_sendingSeesChangedParameter() {
        stubSecret("{}");
        stubParameter(PARAMETER_V1, PARAMETER_V2);
        IoServiceConfigurationResolver resolver = new IoServiceConfigurationResolver(newCache());

        assertThat(resolver.getConfigurationId("SVC-001")).isEqualTo("CONF-001");
        clock.advance(Duration.ofMinutes(6));

        assertThat(resolver.getConfigurationId("SVC-001")).isEqualTo("CONF-002");
        assertThat(resolver.getOrganizationFiscalCode("SVC-001")).isEqualTo("12345678910");
    }

    @Test
    void resolver_webhookState_followsRefreshedSecrets() {
        stubSecret("{}", secretsJson(SECRET_A));
        stubParameter(PARAMETER_V2);
        IoServiceConfigurationResolver resolver = new IoServiceConfigurationResolver(newCache());

        try (LogEventCaptor captor = LogEventCaptor.attachTo(IoServiceConfigurationResolver.class)) {
            assertThat(resolver.getWebhookState("SVC-001")).isEqualTo(IoWebhookServiceState.MISCONFIGURED);
            assertThat(captor.countFatalEvents("SVC-001")).isEqualTo(1);
        }
        clock.advance(Duration.ofMinutes(6));

        assertThat(resolver.getWebhookState("SVC-001")).isEqualTo(IoWebhookServiceState.ACTIVE);
    }

    @Test
    void resolver_webhookEnabledWithOnlyInvalidSecrets_isMisconfigured() {
        stubSecret("{\"SVC-001\":[\"whsec_\"]}");
        stubParameter(PARAMETER_V2);
        IoServiceConfigurationResolver resolver = new IoServiceConfigurationResolver(newCache());

        try (LogEventCaptor captor = LogEventCaptor.attachTo(IoServiceConfigurationResolver.class)) {
            assertThat(resolver.getWebhookState("SVC-001")).isEqualTo(IoWebhookServiceState.MISCONFIGURED);
            assertThat(captor.countFatalEvents("SVC-001")).isEqualTo(1);
        }
    }

    private static final class MutableClock extends Clock {
        private volatile Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
