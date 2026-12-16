package it.pagopa.pn.ioconnector.config;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public record IoWebhookSecrets(Map<String, List<String>> secretsByServiceId) {

    public IoWebhookSecrets {
        Map<String, List<String>> copy = new HashMap<>();
        if (secretsByServiceId != null) {
            secretsByServiceId.forEach((serviceId, secrets) -> copy.put(serviceId, secrets == null ? List.of() : List.copyOf(secrets)));
        }
        secretsByServiceId = Collections.unmodifiableMap(copy);
    }

    public List<String> getSecrets(String serviceId) {
        return secretsByServiceId.getOrDefault(serviceId, List.of());
    }

    @Override
    public String toString() {
        return "IoWebhookSecrets[serviceIds=" + secretsByServiceId.size() + ", secretsByServiceId=***]";
    }
}
