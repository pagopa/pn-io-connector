package it.pagopa.pn.ioconnector.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.pagopa.pn.ioconnector.config.PnIoConnectorConfig;
import it.pagopa.pn.ioconnector.localstack.LocalStackTestConfig;
import it.pagopa.pn.ioconnector.utils.LogEventCaptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static it.pagopa.pn.ioconnector.service.webhook.WebhookTestSupport.secret;
import static it.pagopa.pn.ioconnector.service.webhook.WebhookTestSupport.sign;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Import(LocalStackTestConfig.class)
class IoWebhookControllerIntegrationTest {

    private static final String WEBHOOK_ID = "msg_integration_001";
    private static final String SECRET = secret((byte) 1);

    @Autowired private MockMvc mockMvc;
    @Autowired private SqsClient sqsClient;
    @Autowired private PnIoConnectorConfig config;
    @Autowired private ObjectMapper objectMapper;

    private String queueUrl;

    @BeforeEach
    void purgeQueue() {
        queueUrl = sqsClient.getQueueUrl(r -> r.queueName(config.getSqsWebhookEventsQueueName())).queueUrl();
        sqsClient.purgeQueue(r -> r.queueUrl(queueUrl));
    }

    private void postSigned(String serviceId, String body) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        mockMvc.perform(post("/io-connector/webhook/" + serviceId)
                        .contentType(MediaType.APPLICATION_JSON_VALUE)
                        .header("webhook-id", WEBHOOK_ID)
                        .header("webhook-timestamp", timestamp)
                        .header("webhook-signature", sign(SECRET, WEBHOOK_ID, timestamp, bytes))
                        .content(bytes))
                .andExpect(status().isNoContent());
    }

    private List<Message> receiveMessages(int expected, int waitSeconds) {
        List<Message> messages = new ArrayList<>();
        for (int i = 0; i < 3 && messages.size() < expected; i++) {
            messages.addAll(sqsClient.receiveMessage(r -> r.queueUrl(queueUrl)
                    .maxNumberOfMessages(10).waitTimeSeconds(waitSeconds)).messages());
        }
        return messages;
    }

    @Test
    void receive_activeService_writesOnlyRecognizedEventsOfTheServiceToQueue() throws Exception {
        String processed = "{\"eventType\":\"message.status.processed\",\"serviceId\":\"SVC-WEBHOOK-ACTIVE\",\"messageId\":\"01A\",\"newField\":[1,2]}";
        String rejected = "{\"eventType\":\"message.status.rejected\",\"serviceId\":\"SVC-WEBHOOK-ACTIVE\",\"messageId\":\"01B\",\"rejectionReason\":\"non è valido\"}";
        String test = "{\"eventType\":\"message.test\",\"serviceId\":\"RANDOM-UUID\"}";
        String unknown = "{\"eventType\":\"message.unknown\",\"serviceId\":\"SVC-WEBHOOK-ACTIVE\"}";
        String other = "{\"eventType\":\"message.read.true\",\"serviceId\":\"SVC-OTHER\"}";

        postSigned("SVC-WEBHOOK-ACTIVE", "[" + String.join(",", processed, test, rejected, unknown, other) + "]");

        List<Message> messages = receiveMessages(2, 2);
        assertThat(messages).hasSize(2);
        List<JsonNode> bodies = new ArrayList<>();
        for (Message message : messages) {
            bodies.add(objectMapper.readTree(message.body()));
        }
        assertThat(bodies).allSatisfy(body -> {
            assertThat(body.fieldNames()).toIterable().containsExactlyInAnyOrder("serviceId", "event");
            assertThat(body.get("serviceId").asText()).isEqualTo("SVC-WEBHOOK-ACTIVE");
        });
        assertThat(bodies).extracting(body -> body.get("event"))
                .containsExactlyInAnyOrder(objectMapper.readTree(processed), objectMapper.readTree(rejected));
    }

    @Test
    void receive_registeredInactiveService_returns204AndWritesEventToQueue() throws Exception {
        String processed = "{\"eventType\":\"message.status.processed\",\"serviceId\":\"SVC-WEBHOOK-INACTIVE\"}";

        postSigned("SVC-WEBHOOK-INACTIVE", "[" + processed + "]");

        List<Message> messages = receiveMessages(1, 2);
        assertThat(messages).hasSize(1);
        JsonNode body = objectMapper.readTree(messages.get(0).body());
        assertThat(body.get("serviceId").asText()).isEqualTo("SVC-WEBHOOK-INACTIVE");
        assertThat(body.get("event")).isEqualTo(objectMapper.readTree(processed));
    }

    @Test
    void receive_withAspectLoggingActive_doesNotLogRawBody() throws Exception {
        String sensitive = "{\"eventType\":\"message.status.rejected\",\"serviceId\":\"SVC-WEBHOOK-ACTIVE\","
                + "\"rejectionReason\":\"SENSITIVE-REASON non è valido\"}";

        try (LogEventCaptor captor = LogEventCaptor.attachToAllApplicationLoggers()) {
            postSigned("SVC-WEBHOOK-ACTIVE", "[" + sensitive + "]");

            assertThat(captor.anyMessageContains("receiveIoWebhookEvents")).isTrue();
            assertThat(captor.anyEventContains("SENSITIVE-REASON")).isFalse();
            assertThat(captor.anyEventContains("rejectionReason")).isFalse();
        }
    }
}
