package it.pagopa.pn.ioconnector.middleware.msclient;

import it.pagopa.pn.commons.exceptions.PnHttpResponseException;
import it.pagopa.pn.commons.log.PnLogger;
import it.pagopa.pn.ioconnector.exceptions.PnDataVaultException;
import it.pagopa.pn.ioconnector.generated.openapi.msclient.datavault.v1.api.MessagesApi;
import it.pagopa.pn.ioconnector.generated.openapi.msclient.datavault.v1.api.RecipientsApi;
import it.pagopa.pn.ioconnector.generated.openapi.msclient.datavault.v1.dto.BaseRecipientDto;
import it.pagopa.pn.ioconnector.generated.openapi.msclient.datavault.v1.dto.MessageResponseDto;
import lombok.CustomLog;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

import java.util.Collections;
import java.util.List;

@CustomLog
@Component
@RequiredArgsConstructor
public class DataVaultClient {

    private final RecipientsApi recipientsApi;
    private final MessagesApi messagesApi;

    public List<BaseRecipientDto> deanonymize(String internalId) {
        if (internalId == null || internalId.isBlank()) {
            throw new PnDataVaultException(400, "internalId cannot be null or blank");
        }
        log.logInvokingExternalDownstreamService(PnLogger.EXTERNAL_SERVICES.PN_DATA_VAULT, "recipientsApi");
        List<String> internalIdParam = Collections.singletonList(internalId);
        try {
            return recipientsApi.getRecipientDenominationByInternalId(internalIdParam);
        } catch (PnHttpResponseException e) {
            log.logInvokationResultDownstreamFailed(PnLogger.EXTERNAL_SERVICES.PN_DATA_VAULT,
                    String.format("deanonymize failed - status=%d", e.getStatusCode()), null);
            throw new PnDataVaultException(e.getStatusCode(), e.getMessage());
        } catch (RestClientException ex) {
            log.logInvokationResultDownstreamFailed(PnLogger.EXTERNAL_SERVICES.PN_DATA_VAULT,
                    "deanonymize failed - " + ex.getClass().getSimpleName(), null);
            throw ex;
        }
    }

    public MessageResponseDto getMessageById(String messageId, String senderId) {
        log.logInvokingExternalDownstreamService(PnLogger.EXTERNAL_SERVICES.PN_DATA_VAULT, "messagesApi");
        try {
            return messagesApi.getMessageById(java.util.UUID.fromString(messageId), senderId);
        } catch (PnHttpResponseException e) {
            log.logInvokationResultDownstreamFailed(PnLogger.EXTERNAL_SERVICES.PN_DATA_VAULT,
                    String.format("getMessageById failed - status=%d", e.getStatusCode()), null);
            throw new PnDataVaultException(e.getStatusCode(), e.getMessage());
        }
    }

}
