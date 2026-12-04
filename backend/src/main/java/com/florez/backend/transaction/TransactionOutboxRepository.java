package com.florez.backend.transaction;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TransactionOutboxRepository extends JpaRepository<TransactionOutboxEvent, Long> {

    /**
     * Bloquea el siguiente lote sin publicar. {@code SKIP LOCKED} hace que dos
     * instancias de la API corriendo el relay a la vez se repartan las filas en
     * lugar de publicar dos veces el mismo evento o esperarse entre si.
     */
    @Query(value = """
            SELECT * FROM transaction_outbox
            WHERE published_at IS NULL
            ORDER BY id
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<TransactionOutboxEvent> lockUnpublishedBatch(@Param("limit") int limit);

    Optional<TransactionOutboxEvent> findByTransactionId(UUID transactionId);
}
