package com.florez.backend.transaction;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/**
 * Evento pendiente de publicar en Kafka. Se persiste en la misma transaccion
 * de BD que la {@link Transaction}, asi que o se guardan ambos o ninguno;
 * {@link TransactionOutboxRelay} lo publica despues y lo marca como enviado.
 */
@Entity
@Table(name = "transaction_outbox")
@Getter
@NoArgsConstructor
public class TransactionOutboxEvent {

    private static final int MAX_ERROR_LENGTH = 1000;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "transaction_id", nullable = false, updatable = false)
    private UUID transactionId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "published_at")
    private Instant publishedAt;

    @Column(nullable = false)
    private int attempts;

    @Column(name = "last_error", columnDefinition = "TEXT")
    private String lastError;

    public TransactionOutboxEvent(UUID transactionId) {
        this.transactionId = transactionId;
        this.createdAt = Instant.now();
    }

    void markPublished(Instant publishedAt) {
        this.attempts++;
        this.publishedAt = publishedAt;
        this.lastError = null;
    }

    void recordFailure(Throwable error) {
        this.attempts++;
        String message = error.getClass().getSimpleName() + ": " + error.getMessage();
        this.lastError = message.length() > MAX_ERROR_LENGTH ? message.substring(0, MAX_ERROR_LENGTH) : message;
    }
}
