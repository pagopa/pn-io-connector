package it.pagopa.pn.ioconnector.config;

import it.pagopa.pn.commons.exceptions.PnInternalException;
import it.pagopa.pn.ioconnector.exceptions.PnIoConnectorExceptionCodes;
import lombok.CustomLog;
import org.springframework.util.StringUtils;

import java.util.List;

@CustomLog
public class IoServiceConfigurationResolver {

    private final IoServiceConfigurationCache cache;

    public IoServiceConfigurationResolver(IoServiceConfigurationCache cache) {
        this.cache = cache;
    }

    public IoServiceConfiguration getConfiguration(String serviceId) {
        IoServiceConfiguration configuration = cache.getServiceConfigurations().get(serviceId);
        if (configuration == null) {
            throw new PnInternalException("No configuration specified for serviceId: " + serviceId,
                    PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_SERVICE_NOT_CONFIGURED);
        }
        return configuration;
    }

    public String getConfigurationId(String serviceId) {
        String configurationId = getConfiguration(serviceId).configurationId();
        if (!StringUtils.hasText(configurationId)) {
            throw new PnInternalException("Missing configurationId for serviceId: " + serviceId,
                    PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_MISSING_IO_CONFIGURATION_ID);
        }
        return configurationId;
    }

    public String getOrganizationFiscalCode(String serviceId) {
        String organizationFiscalCode = getConfiguration(serviceId).organizationFiscalCode();
        if (!StringUtils.hasText(organizationFiscalCode)) {
            throw new PnInternalException("Missing organizationFiscalCode for serviceId: " + serviceId,
                    PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_MISSING_ORGANIZATION_FISCAL_CODE);
        }
        return organizationFiscalCode;
    }

    public IoWebhookServiceState getWebhookState(String serviceId) {
        IoServiceConfiguration configuration = cache.getServiceConfigurations().get(serviceId);
        if (configuration == null) {
            return IoWebhookServiceState.NOT_CONFIGURED;
        }
        boolean hasSecrets = !cache.getWebhookSecrets().getSecrets(serviceId).isEmpty();
        if (!configuration.webhookEnabled()) {
            return hasSecrets ? IoWebhookServiceState.REGISTERED_INACTIVE : IoWebhookServiceState.NOT_CONFIGURED;
        }
        if (!hasSecrets) {
            log.fatal("Webhook enabled but no signing secrets configured for serviceId: {}", serviceId);
            return IoWebhookServiceState.MISCONFIGURED;
        }
        return IoWebhookServiceState.ACTIVE;
    }

    public boolean isServiceConfigured(String serviceId) {
        return cache.getServiceConfigurations().get(serviceId) != null;
    }

    public List<String> getWebhookSecrets(String serviceId) {
        return cache.getWebhookSecrets().getSecrets(serviceId);
    }
}
