package it.pagopa.pn.ioconnector.service.io;

import it.pagopa.pn.commons.exceptions.PnInternalException;
import it.pagopa.pn.commons.exceptions.PnRuntimeException;
import it.pagopa.pn.ioconnector.exceptions.PnIoConnectorExceptionCodes;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.pagopa.pn.commons.utils.MDCUtils;
import it.pagopa.pn.ioconnector.model.EventType;
import it.pagopa.pn.ioconnector.utils.IoConnectorMDCUtils;
import lombok.CustomLog;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.sqs.SqsClient;

import it.pagopa.pn.ioconnector.config.PnIoConnectorConfig;
import it.pagopa.pn.ioconnector.generated.openapi.server.v1.dto.MessageRequest;
import it.pagopa.pn.ioconnector.generated.openapi.server.v1.dto.MessageResponse;
import it.pagopa.pn.ioconnector.middleware.db.IOConnectorRequestDao;
import it.pagopa.pn.ioconnector.middleware.db.entities.IOConnectorRequestEntity;
import it.pagopa.pn.ioconnector.model.MessageSendRequest;

import static it.pagopa.pn.ioconnector.utils.LogUtils.HANDLE_SEND_REQUEST;

@Service
@CustomLog
@RequiredArgsConstructor
public class MessageService {

    private final SqsClient sqsClient;
    private final ObjectMapper objectMapper;
    private final PnIoConnectorConfig config;
    private final IOConnectorRequestDao requestDao;

    public Optional<MessageResponse> handleSendRequest(String cxId, MessageRequest request) {
        Map<String, String> mdcEntries = new HashMap<>();
        mdcEntries.put(MDCUtils.MDC_PN_CTX_REQUEST_ID, request.getRequestId());
        mdcEntries.put(MDCUtils.MDC_PN_IUN_KEY, request.getIun());
        mdcEntries.put(MDCUtils.MDC_CX_ID_KEY, request.getRecipientTaxId());
        Map<String, String> previousMdc = IoConnectorMDCUtils.addToContext(mdcEntries);
        log.logStartingProcess(HANDLE_SEND_REQUEST);
        try {
            Optional<IOConnectorRequestEntity> existing = requestDao.findByIdConsistentRead(request.getRequestId());
            if (existing.isPresent()) {
                if (isSamePayload(cxId, request, existing.get())) {
                    log.info("Richiesta duplicata con payload identico — requestId={}", request.getRequestId());
                    return Optional.empty();
                } else {
                    throw new PnRuntimeException(
                        "Request ID already exists with different payload",
                        PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_REQUEST_CONFLICT,
                        HttpStatus.CONFLICT.value(),
                        new ArrayList<>()
                    );
                }
            }

            long pollingMaxMins = request.getPollingMaxMins() != null ? request.getPollingMaxMins() : config.getPollingIntervalMins();
            MessageSendRequest sqsMsg = MessageSendRequest.builder()
                .requestId(request.getRequestId())
                .xPagopaIoConCxId(cxId)
                .iun(request.getIun())
                .recipientTaxId(request.getRecipientTaxId())
                .senderServiceId(request.getSenderServiceId())
                .messageId(request.getMessageId())
                .dueDate(request.getDueDate())
                .pollingMaxDate(Instant.now().plus(pollingMaxMins, ChronoUnit.MINUTES))
                .createdAt(Instant.now())
                .build();

            log.info("Richiesta presa in carico — requestId={} iun={} senderServiceId={}",
                    sqsMsg.getRequestId(),
                    sqsMsg.getIun(),
                    sqsMsg.getSenderServiceId());

            String messageBody;
            try {
                messageBody = objectMapper.writeValueAsString(sqsMsg);
            } catch (JsonProcessingException e) {
                throw new PnInternalException("Failed to serialize SQS message",
                        PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_MESSAGE_SERIALIZATION_ERROR, e);
            }
            String queueUrl = sqsClient.getQueueUrl(r -> r.queueName(config.getSqsSendQueueName())).queueUrl();

            requestDao.save(buildAcceptedEntity(cxId, sqsMsg, request));
            log.debug("Inserting data {} in SQS {}", sqsMsg, config.getSqsSendQueueName());
            sqsClient.sendMessage(r -> IoConnectorMDCUtils.withAwsTraceHeader(r.queueUrl(queueUrl).messageBody(messageBody)));
            log.info("Inserted data in SQS {}", config.getSqsSendQueueName());

            log.logEndingProcess(HANDLE_SEND_REQUEST);
            return Optional.of(new MessageResponse()
                .requestId(sqsMsg.getRequestId()).xPagopaIoConCxId(cxId)
                .status(MessageResponse.StatusEnum.ACCEPTED));

        } catch (Exception e) {
            log.logEndingProcess(HANDLE_SEND_REQUEST, false, e.getMessage(), e);
            throw e;
        } finally {
            IoConnectorMDCUtils.restoreContext(previousMdc);
        }
    }

    private boolean isSamePayload(String cxId, MessageRequest request, IOConnectorRequestEntity entity) {
        if (!cxId.equals(entity.getXPagopaIoConCxId())) {
            return false;
        }
        return request.getMessageId().equals(entity.getMessageId());
    }

    private IOConnectorRequestEntity buildAcceptedEntity(String cxId, MessageSendRequest sqsMsg, MessageRequest request) {
        return IOConnectorRequestEntity.builder()
                .requestId(sqsMsg.getRequestId())
                .xPagopaIoConCxId(cxId)
                .iun(sqsMsg.getIun())
                .recipientTaxId(sqsMsg.getRecipientTaxId())
                .senderServiceId(sqsMsg.getSenderServiceId())
                .messageId(request.getMessageId())
                .eventList(List.of(
                        IOConnectorRequestEntity.Event.builder()
                                .eventDate(Instant.now().toString())
                                .status(EventType.ACCEPTED.name())
                                .build()
                ))
                .status(EventType.ACCEPTED.name())
                .pollingMaxDate(sqsMsg.getPollingMaxDate() != null ? sqsMsg.getPollingMaxDate().toString() : null)
                .createdAt(sqsMsg.getCreatedAt() != null ? sqsMsg.getCreatedAt().toString() : null)
                .build();
    }
}
