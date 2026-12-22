package it.pagopa.pn.ioconnector.service.io;

import it.pagopa.pn.commons.exceptions.PnInternalException;
import it.pagopa.pn.commons.exceptions.PnRuntimeException;
import it.pagopa.pn.ioconnector.exceptions.PnIoConnectorExceptionCodes;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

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
import it.pagopa.pn.ioconnector.generated.openapi.server.v1.dto.Attachment;
import it.pagopa.pn.ioconnector.generated.openapi.server.v1.dto.MessageRequest;
import it.pagopa.pn.ioconnector.generated.openapi.server.v1.dto.MessageResponse;
import it.pagopa.pn.ioconnector.generated.openapi.server.v1.dto.PaymentData;
import it.pagopa.pn.ioconnector.generated.openapi.server.v1.dto.PaymentsDataItem;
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
            validatePayments(request);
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
                .subject(request.getSubject())
                .markdown(request.getMarkdown())
                .attachments(request.getAttachments() != null
                    ? request.getAttachments().stream()
                        .map(a -> MessageSendRequest.Attachment.builder()
                            .id(a.getId())
                            .fileKey(a.getFileKey())
                            .name(a.getName())
                            .build())
                        .collect(Collectors.toList())
                    : null)
                .sensitiveContent(request.getSensitiveContent())
                .dueDate(request.getDueDate())
                .paymentData(
                    request.getPaymentData() != null ?
                    MessageSendRequest.PaymentData.builder().
                        amount(request.getPaymentData().getAmount()).
                        noticeCode(request.getPaymentData().getNoticeCode()).
                        creditorTaxId(request.getPaymentData().getCreditorTaxId()).
                        invalidAfterDueDate(request.getPaymentData().getInvalidAfterDueDate()).
                        build() : null)
                .paymentsData(toSqsPaymentsData(request.getPaymentsData()))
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

    private void validatePayments(MessageRequest request) {
        List<PaymentsDataItem> paymentsData = request.getPaymentsData();
        if (paymentsData == null) {
            return;
        }
        if (request.getPaymentData() != null) {
            throw new PnRuntimeException(
                "Invalid payment data",
                "paymentData and paymentsData cannot be set together",
                HttpStatus.BAD_REQUEST.value(),
                PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_PAYMENT_DATA_CONFLICT,
                "paymentsData",
                "paymentData and paymentsData are mutually exclusive"
            );
        }
        Set<PaymentKey> keys = new HashSet<>();
        for (PaymentsDataItem item : paymentsData) {
            if (!keys.add(new PaymentKey(item.getCreditorTaxId(), item.getNoticeCode()))) {
                throw new PnRuntimeException(
                    "Invalid payment data",
                    "Duplicated payment notice in paymentsData",
                    HttpStatus.BAD_REQUEST.value(),
                    PnIoConnectorExceptionCodes.ERROR_CODE_IOCONNECTOR_DUPLICATED_PAYMENTS_DATA,
                    "paymentsData",
                    "Duplicated notice: noticeCode=" + item.getNoticeCode()
                );
            }
        }
    }

    private record PaymentKey(String creditorTaxId, String noticeCode) {}

    private boolean isSamePayload(String cxId, MessageRequest request, IOConnectorRequestEntity entity) {
        return Objects.equals(cxId, entity.getXPagopaIoConCxId())
            && Objects.equals(request.getIun(), entity.getIun())
            && Objects.equals(request.getRecipientTaxId(), entity.getRecipientTaxId())
            && Objects.equals(request.getSenderServiceId(), entity.getSenderServiceId())
            && Objects.equals(request.getSubject(), entity.getSubject())
            && Objects.equals(request.getMarkdown(), entity.getMarkdown())
            && Objects.equals(request.getSensitiveContent(), entity.getSensitiveContent())
            && isSameAttachments(request.getAttachments(), entity.getAttachments())
            && isSamePaymentData(request.getPaymentData(), entity.getPaymentData())
            && isSamePaymentsData(request.getPaymentsData(), entity.getPaymentsData());
    }

    private boolean isSamePaymentsData(List<PaymentsDataItem> requestItems,
                                       List<IOConnectorRequestEntity.PaymentsDataItem> entityItems) {
        if (requestItems == null && entityItems == null) return true;
        if (requestItems == null || entityItems == null) return false;
        if (requestItems.size() != entityItems.size()) return false;
        for (int i = 0; i < requestItems.size(); i++) {
            PaymentsDataItem req = requestItems.get(i);
            IOConnectorRequestEntity.PaymentsDataItem ent = entityItems.get(i);
            if (!Objects.equals(req.getAmount(), ent.getAmount())
                    || !Objects.equals(req.getNoticeCode(), ent.getNoticeCode())
                    || !Objects.equals(req.getCreditorTaxId(), ent.getCreditorTaxId())) {
                return false;
            }
        }
        return true;
    }

    private List<MessageSendRequest.PaymentsDataItem> toSqsPaymentsData(List<PaymentsDataItem> items) {
        if (items == null) return null;
        return items.stream()
                .map(i -> MessageSendRequest.PaymentsDataItem.builder()
                        .amount(i.getAmount())
                        .noticeCode(i.getNoticeCode())
                        .creditorTaxId(i.getCreditorTaxId())
                        .build())
                .collect(Collectors.toList());
    }

    private List<IOConnectorRequestEntity.PaymentsDataItem> toEntityPaymentsData(List<MessageSendRequest.PaymentsDataItem> items) {
        if (items == null) return null;
        return items.stream()
                .map(i -> IOConnectorRequestEntity.PaymentsDataItem.builder()
                        .amount(i.getAmount())
                        .noticeCode(i.getNoticeCode())
                        .creditorTaxId(i.getCreditorTaxId())
                        .build())
                .collect(Collectors.toList());
    }

    private boolean isSameAttachments(List<Attachment> requestAttachments,
                                       List<IOConnectorRequestEntity.Attachment> entityAttachments) {
        if (requestAttachments == null && entityAttachments == null) return true;
        if (requestAttachments == null || entityAttachments == null) return false;
        if (requestAttachments.size() != entityAttachments.size()) return false;
        for (int i = 0; i < requestAttachments.size(); i++) {
            Attachment req = requestAttachments.get(i);
            IOConnectorRequestEntity.Attachment ent = entityAttachments.get(i);
            if (!Objects.equals(req.getId(), ent.getId())
                    || !Objects.equals(req.getFileKey(), ent.getFileKey())
                    || !Objects.equals(req.getName(), ent.getName())) {
                return false;
            }
        }
        return true;
    }

    private boolean isSamePaymentData(PaymentData requestPd, IOConnectorRequestEntity.PaymentData entityPd) {
        if (requestPd == null && entityPd == null) return true;
        if (requestPd == null || entityPd == null) return false;
        return Objects.equals(requestPd.getAmount(), entityPd.getAmount())
            && Objects.equals(requestPd.getNoticeCode(), entityPd.getNoticeCode())
            && Objects.equals(requestPd.getCreditorTaxId(), entityPd.getCreditorTaxId())
            && Objects.equals(requestPd.getInvalidAfterDueDate(), entityPd.getInvalidAfterDueDate());
    }

    private IOConnectorRequestEntity buildAcceptedEntity(String cxId, MessageSendRequest sqsMsg, MessageRequest request) {
        return IOConnectorRequestEntity.builder()
                .requestId(sqsMsg.getRequestId())
                .xPagopaIoConCxId(cxId)
                .iun(sqsMsg.getIun())
                .recipientTaxId(sqsMsg.getRecipientTaxId())
                .senderServiceId(sqsMsg.getSenderServiceId())
                .subject(sqsMsg.getSubject())
                .markdown(sqsMsg.getMarkdown())
                .sensitiveContent(sqsMsg.getSensitiveContent())
                .paymentData(sqsMsg.getPaymentData() != null
                        ? IOConnectorRequestEntity.PaymentData.builder()
                        .amount(sqsMsg.getPaymentData().getAmount())
                        .noticeCode(sqsMsg.getPaymentData().getNoticeCode())
                        .creditorTaxId(sqsMsg.getPaymentData().getCreditorTaxId())
                        .invalidAfterDueDate(sqsMsg.getPaymentData().getInvalidAfterDueDate())
                        .build()
                        : null)
                .paymentsData(toEntityPaymentsData(sqsMsg.getPaymentsData()))
                .attachments(sqsMsg.getAttachments() != null
                    ? sqsMsg.getAttachments().stream()
                        .map(a -> IOConnectorRequestEntity.Attachment.builder()
                            .id(a.getId())
                            .fileKey(a.getFileKey())
                            .name(a.getName())
                            .build())
                        .collect(Collectors.toList())
                    : null)
                .status(EventType.ACCEPTED.name())
                .pollingMaxDate(sqsMsg.getPollingMaxDate().toString())
                .eventList(List.of(
                        IOConnectorRequestEntity.Event.builder()
                                .eventDate(Instant.now().toString())
                                .status(EventType.ACCEPTED.name())
                                .build()
                ))
                .createdAt(Instant.now().toString())
                .build();
    }
}
