package it.pagopa.pn.ioconnector.middleware.db;

import it.pagopa.pn.ioconnector.config.PnIoConnectorConfig;
import it.pagopa.pn.ioconnector.middleware.db.entities.IOConnectorRequestEntity;
import it.pagopa.pn.ioconnector.model.EventType;
import it.pagopa.pn.ioconnector.model.OutcomeSource;
import lombok.CustomLog;
import org.springframework.stereotype.Repository;
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbEnhancedClient;
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbIndex;
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable;
import software.amazon.awssdk.enhanced.dynamodb.Key;
import software.amazon.awssdk.enhanced.dynamodb.TableSchema;
import software.amazon.awssdk.enhanced.dynamodb.mapper.BeanTableSchema;
import software.amazon.awssdk.enhanced.dynamodb.model.QueryConditional;
import software.amazon.awssdk.enhanced.dynamodb.model.UpdateItemEnhancedRequest;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Repository
@CustomLog
public class IOConnectorRequestDaoImpl implements IOConnectorRequestDao {

    private static final BeanTableSchema<IOConnectorRequestEntity.Event> EVENT_SCHEMA =
            TableSchema.fromBean(IOConnectorRequestEntity.Event.class);

    private final DynamoDbTable<IOConnectorRequestEntity> requestsTable;
    private final DynamoDbClient dynamoDbClient;
    private final String tableName;

    public IOConnectorRequestDaoImpl(DynamoDbEnhancedClient dynamoDbEnhancedClient,
                                     DynamoDbClient dynamoDbClient,
                                     PnIoConnectorConfig config) {
        this.dynamoDbClient = dynamoDbClient;
        this.tableName = config.getDynamodbTableName();
        this.requestsTable = dynamoDbEnhancedClient.table(
                tableName,
                TableSchema.fromBean(IOConnectorRequestEntity.class));
    }

    @Override
    public void save(IOConnectorRequestEntity entity) {
        requestsTable.putItem(entity);
    }

    @Override
    public Optional<IOConnectorRequestEntity> findById(String requestId) {
        Key key = Key.builder().partitionValue(requestId).build();
        return Optional.ofNullable(requestsTable.getItem(key));
    }

    @Override
    public Optional<IOConnectorRequestEntity> findByIdConsistentRead(String requestId) {
        log.debug("findByIdConsistentRead requestId={}", requestId);
        Key key = Key.builder().partitionValue(requestId).build();
        return Optional.ofNullable(requestsTable.getItem(r -> r.key(key).consistentRead(true)));
    }

    @Override
    public Optional<IOConnectorRequestEntity> findByIoMessageId(String ioMessageId) {
        log.debug("findByIoMessageId ioMessageId={}", ioMessageId);
        DynamoDbIndex<IOConnectorRequestEntity> index =
                requestsTable.index(IOConnectorRequestEntity.GSI_IO_MESSAGE_ID_INDEX);
        QueryConditional condition = QueryConditional.keyEqualTo(k -> k.partitionValue(ioMessageId));
        return index.query(q -> q.queryConditional(condition))
                .stream()
                .flatMap(page -> page.items().stream())
                .findFirst();
    }

    @Override
    public IOConnectorRequestEntity update(IOConnectorRequestEntity entity) {
        entity.setUpdatedAt(Instant.now().toString());
        UpdateItemEnhancedRequest<IOConnectorRequestEntity> request =
                UpdateItemEnhancedRequest.builder(IOConnectorRequestEntity.class)
                        .item(entity)
                        .ignoreNulls(true)
                        .build();
        return requestsTable.updateItem(request);
    }

    @Override
    public boolean acquireType(String requestId, EventType type, IOConnectorRequestEntity.Event event, boolean pending) {
        String addClause = pending ? "ADD reachedTypes :t, pendingTypes :t " : "ADD reachedTypes :t ";
        Map<String, AttributeValue> values = new HashMap<>();
        values.put(":t", AttributeValue.fromSs(List.of(type.name())));
        values.put(":tv", AttributeValue.fromS(type.name()));
        values.put(":ev", eventListValue(event));
        values.put(":empty", AttributeValue.fromL(List.of()));
        values.put(":now", AttributeValue.fromS(Instant.now().toString()));
        UpdateItemRequest request = UpdateItemRequest.builder()
                .tableName(tableName)
                .key(key(requestId))
                .updateExpression(addClause
                        + "SET eventList = list_append(if_not_exists(eventList, :empty), :ev), updatedAt = :now")
                .conditionExpression("NOT contains(reachedTypes, :tv)")
                .expressionAttributeValues(values)
                .build();
        try {
            dynamoDbClient.updateItem(request);
            return true;
        } catch (ConditionalCheckFailedException e) {
            log.debug("acquireType type already reached requestId={} type={}", requestId, type);
            return false;
        }
    }

    @Override
    public void raiseStatus(String requestId, EventType type) {
        UpdateItemRequest request = UpdateItemRequest.builder()
                .tableName(tableName)
                .key(key(requestId))
                .updateExpression("SET statusRank = :r, #status = :s, updatedAt = :now")
                .conditionExpression("attribute_not_exists(statusRank) OR statusRank < :r")
                .expressionAttributeNames(Map.of("#status", "status"))
                .expressionAttributeValues(Map.of(
                        ":r", AttributeValue.fromN(String.valueOf(type.getProgressionRank())),
                        ":s", AttributeValue.fromS(type.name()),
                        ":now", AttributeValue.fromS(Instant.now().toString())))
                .build();
        try {
            dynamoDbClient.updateItem(request);
        } catch (ConditionalCheckFailedException e) {
            log.debug("raiseStatus rank not raised requestId={} type={}", requestId, type);
        }
    }

    @Override
    public void removePendingType(String requestId, EventType type) {
        UpdateItemRequest request = UpdateItemRequest.builder()
                .tableName(tableName)
                .key(key(requestId))
                .updateExpression("DELETE pendingTypes :t")
                .expressionAttributeValues(Map.of(":t", AttributeValue.fromSs(List.of(type.name()))))
                .build();
        dynamoDbClient.updateItem(request);
    }

    @Override
    public boolean saveSentToIo(String requestId, String ioMessageId, OutcomeSource outcomeSource, IOConnectorRequestEntity.Event event) {
        Map<String, AttributeValue> values = new HashMap<>();
        values.put(":io", AttributeValue.fromS(ioMessageId));
        values.put(":s", AttributeValue.fromS(EventType.SENT_TO_IO.name()));
        values.put(":src", AttributeValue.fromS(outcomeSource.name()));
        return appendEventIfNotSent(requestId, "ioMessageId = :io, #status = :s, outcomeSource = :src, ", values, event);
    }

    @Override
    public boolean closeWithStatus(String requestId, EventType status, IOConnectorRequestEntity.Event event) {
        Map<String, AttributeValue> values = new HashMap<>();
        values.put(":s", AttributeValue.fromS(status.name()));
        return appendEventIfNotSent(requestId, "#status = :s, ", values, event);
    }

    private boolean appendEventIfNotSent(String requestId, String assignments,
                                         Map<String, AttributeValue> values, IOConnectorRequestEntity.Event event) {
        values.put(":ev", eventListValue(event));
        values.put(":empty", AttributeValue.fromL(List.of()));
        values.put(":now", AttributeValue.fromS(Instant.now().toString()));
        UpdateItemRequest request = UpdateItemRequest.builder()
                .tableName(tableName)
                .key(key(requestId))
                .updateExpression("SET " + assignments
                        + "eventList = list_append(if_not_exists(eventList, :empty), :ev), updatedAt = :now")
                .conditionExpression("attribute_not_exists(ioMessageId)")
                .expressionAttributeNames(Map.of("#status", "status"))
                .expressionAttributeValues(values)
                .build();
        try {
            dynamoDbClient.updateItem(request);
            return true;
        } catch (ConditionalCheckFailedException e) {
            log.debug("ioMessageId already present, write skipped requestId={}", requestId);
            return false;
        }
    }

    private Map<String, AttributeValue> key(String requestId) {
        return Map.of(IOConnectorRequestEntity.COL_REQUEST_ID, AttributeValue.fromS(requestId));
    }

    private AttributeValue eventListValue(IOConnectorRequestEntity.Event event) {
        return AttributeValue.fromL(List.of(AttributeValue.fromM(EVENT_SCHEMA.itemToMap(event, true))));
    }
}
