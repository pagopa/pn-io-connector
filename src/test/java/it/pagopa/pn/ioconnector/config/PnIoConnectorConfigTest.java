package it.pagopa.pn.ioconnector.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueResponse;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetParameterRequest;
import software.amazon.awssdk.services.ssm.model.GetParameterResponse;
import software.amazon.awssdk.services.ssm.model.Parameter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PnIoConnectorConfigTest {

    private static final String PARAMETER_NAME = "IoConnectorServiceConfiguration";
    private static final String SECRET_NAME = "Pn-IO-Connector-Webhook-Secrets";

    @Mock private SsmClient ssmClient;
    @Mock private SecretsManagerClient secretsManagerClient;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void ioServiceConfigurationCache_passesConfiguredNamesToAwsClientsAndFeedsResolver() {
        PnIoConnectorConfig config = new PnIoConnectorConfig();
        config.setServiceConfigurationsParameterName(PARAMETER_NAME);
        config.setWebhookSecretsName(SECRET_NAME);
        when(secretsManagerClient.getSecretValue(any(GetSecretValueRequest.class)))
                .thenReturn(GetSecretValueResponse.builder().secretString("{}").build());
        when(ssmClient.getParameter(any(GetParameterRequest.class)))
                .thenReturn(GetParameterResponse.builder()
                        .parameter(Parameter.builder().name(PARAMETER_NAME).value(
                                "{\"SVC-001\":{\"configurationId\":\"CONF-001\",\"organizationFiscalCode\":\"12345678910\"}}")
                                .build())
                        .build());

        IoServiceConfigurationCache cache = config.ioServiceConfigurationCache(secretsManagerClient, ssmClient, objectMapper);
        IoServiceConfigurationResolver resolver = config.ioServiceConfigurationResolver(cache);

        ArgumentCaptor<GetSecretValueRequest> secretRequest = ArgumentCaptor.forClass(GetSecretValueRequest.class);
        ArgumentCaptor<GetParameterRequest> parameterRequest = ArgumentCaptor.forClass(GetParameterRequest.class);
        verify(secretsManagerClient).getSecretValue(secretRequest.capture());
        verify(ssmClient).getParameter(parameterRequest.capture());
        assertThat(secretRequest.getValue().secretId()).isEqualTo(SECRET_NAME);
        assertThat(parameterRequest.getValue().name()).isEqualTo(PARAMETER_NAME);
        assertThat(resolver.getConfigurationId("SVC-001")).isEqualTo("CONF-001");
    }
}
