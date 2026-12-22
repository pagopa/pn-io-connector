package it.pagopa.pn.ioconnector.middleware.db;

import it.pagopa.pn.ioconnector.middleware.db.entities.IOConnectorRequestEntity;
import it.pagopa.pn.ioconnector.model.EventType;
import it.pagopa.pn.ioconnector.model.OutcomeSource;

import java.util.Optional;

public interface IOConnectorRequestDao {

    void save(IOConnectorRequestEntity entity);

    Optional<IOConnectorRequestEntity> findById(String requestId);

    Optional<IOConnectorRequestEntity> findByIdConsistentRead(String requestId);

    Optional<IOConnectorRequestEntity> findByIoMessageId(String ioMessageId);

    IOConnectorRequestEntity update(IOConnectorRequestEntity entity);

    boolean acquireType(String requestId, EventType type, IOConnectorRequestEntity.Event event, boolean pending);

    void raiseStatus(String requestId, EventType type);

    void removePendingType(String requestId, EventType type);

    boolean saveSentToIo(String requestId, String ioMessageId, OutcomeSource outcomeSource, IOConnectorRequestEntity.Event event);

    boolean closeWithStatus(String requestId, EventType status, IOConnectorRequestEntity.Event event);
}
