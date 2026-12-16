package it.pagopa.pn.ioconnector.config;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.pagopa.pn.commons.exceptions.PnInternalException;
import it.pagopa.pn.ioconnector.exceptions.PnIoConnectorExceptionCodes;
import lombok.CustomLog;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetParameterRequest;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

@CustomLog
public class IoServiceConfigurationCache {

    static final Duration CACHE_EXPIRATION = Duration.ofMinutes(5);
    private static final String SECRET_PREFIX = "whsec_";
    private static final int SECRET_LENGTH_BYTES = 32;

    private final CachedResource<IoWebhookSecrets> webhookSecrets;
    private final CachedResource<Map<String, IoServiceConfiguration>> serviceConfigurations;

    public IoServiceConfigurationCache(SecretsManagerClient secretsManagerClient,
                                       SsmClient ssmClient,
                                       ObjectMapper objectMapper,
                                       String webhookSecretsName,
                                       String serviceConfigurationsParameterName,
                                       Clock clock) {
        this.webhookSecrets = new CachedResource<>(webhookSecretsName, clock,
                () -> loadWebhookSecrets(secretsManagerClient, objectMapper, webhookSecretsName));
        this.serviceConfigurations = new CachedResource<>(serviceConfigurationsParameterName, clock,
                () -> loadServiceConfigurations(ssmClient, objectMapper, serviceConfigurationsParameterName));
    }

    public Map<String, IoServiceConfiguration> getServiceConfigurations() {
        return serviceConfigurations.get();
    }

    public IoWebhookSecrets getWebhookSecrets() {
        return webhookSecrets.get();
    }

    private static IoWebhookSecrets loadWebhookSecrets(SecretsManagerClient secretsManagerClient,
                                                       ObjectMapper objectMapper,
                                                       String secretName) {
        String secretString;
        try {
            secretString = secretsManagerClient
                    .getSecretValue(GetSecretValueRequest.builder().secretId(secretName).build())
                    .secretString();
        } catch (Exception e) {
            throw new PnInternalException("Failed to retrieve value from Secrets Manager: " + secretName
                    + " - " + e.getClass().getSimpleName(),
                    PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_SECRETSMANAGER_ERROR, e);
        }
        IoWebhookSecrets secrets;
        try {
            secrets = parseWebhookSecrets(objectMapper.readTree(secretString), secretName);
        } catch (Exception e) {
            throw new PnInternalException("Failed to parse value from Secrets Manager: " + secretName
                    + " - " + e.getClass().getSimpleName(),
                    PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_SECRETSMANAGER_ERROR);
        }
        int validSecrets = secrets.secretsByServiceId().values().stream().mapToInt(List::size).sum();
        log.info("Loaded {} - services: {}, valid signing secrets: {}",
                secretName, secrets.secretsByServiceId().size(), validSecrets);
        return secrets;
    }

    private static IoWebhookSecrets parseWebhookSecrets(JsonNode root, String secretName) {
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("not a JSON object");
        }
        Map<String, List<String>> result = new HashMap<>();
        root.properties().forEach(entry -> {
            List<String> valid = parseServiceSecrets(entry.getKey(), entry.getValue(), secretName);
            if (!valid.isEmpty()) {
                result.put(entry.getKey(), valid);
            }
        });
        return new IoWebhookSecrets(result);
    }

    private static List<String> parseServiceSecrets(String serviceId, JsonNode node, String secretName) {
        if (node == null || !node.isArray()) {
            log.warn("Invalid signing secrets list discarded in {} - serviceId: {}", secretName, serviceId);
            return List.of();
        }
        List<String> valid = new ArrayList<>();
        for (int i = 0; i < node.size(); i++) {
            JsonNode element = node.get(i);
            if (element.isTextual() && isValidSecret(element.asText())) {
                valid.add(element.asText());
            } else {
                log.warn("Invalid signing secret discarded in {} - serviceId: {}, index: {}", secretName, serviceId, i);
            }
        }
        return valid;
    }

    private static boolean isValidSecret(String value) {
        if (!value.startsWith(SECRET_PREFIX)) {
            return false;
        }
        try {
            return Base64.getDecoder().decode(value.substring(SECRET_PREFIX.length())).length == SECRET_LENGTH_BYTES;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static Map<String, IoServiceConfiguration> loadServiceConfigurations(SsmClient ssmClient,
                                                                                ObjectMapper objectMapper,
                                                                                String parameterName) {
        try {
            String value = ssmClient.getParameter(GetParameterRequest.builder().name(parameterName).build())
                    .parameter().value();
            Map<String, IoServiceConfiguration> parsed = objectMapper.readValue(value, new TypeReference<>() {});
            Map<String, IoServiceConfiguration> result = parsed == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new HashMap<>(parsed));
            log.info("Loaded {} - services: {}", parameterName, result.size());
            return result;
        } catch (Exception e) {
            throw new PnInternalException("Failed to retrieve value from Parameter Store: " + parameterName
                    + " - " + e.getClass().getSimpleName(),
                    PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_PARAMETERSTORE_ERROR, e);
        }
    }

    private static final class CachedResource<T> {
        private final String name;
        private final Clock clock;
        private final Supplier<T> loader;
        private final ReentrantLock lock = new ReentrantLock();
        private volatile Snapshot<T> snapshot;

        private CachedResource(String name, Clock clock, Supplier<T> loader) {
            this.name = name;
            this.clock = clock;
            this.loader = loader;
            this.snapshot = new Snapshot<>(loader.get(), clock.instant().plus(CACHE_EXPIRATION));
        }

        private T get() {
            Snapshot<T> current = snapshot;
            if (clock.instant().isBefore(current.expiresAt())) {
                return current.value();
            }
            if (!lock.tryLock()) {
                return current.value();
            }
            try {
                current = snapshot;
                if (clock.instant().isBefore(current.expiresAt())) {
                    return current.value();
                }
                try {
                    snapshot = new Snapshot<>(loader.get(), clock.instant().plus(CACHE_EXPIRATION));
                } catch (PnInternalException e) {
                    log.fatal("Unable to refresh {}, keeping last valid value - {}",
                            name, e.getProblem().getDetail());
                    snapshot = new Snapshot<>(current.value(), clock.instant().plus(CACHE_EXPIRATION));
                }
                return snapshot.value();
            } finally {
                lock.unlock();
            }
        }
    }

    private record Snapshot<T>(T value, Instant expiresAt) {
    }
}
