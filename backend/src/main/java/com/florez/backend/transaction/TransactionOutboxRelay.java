package com.florez.backend.transaction;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Publica en Kafka los eventos del outbox. Un evento solo se marca como
 * publicado cuando el broker confirma la escritura; si el envio falla o el
 * proceso muere a mitad de camino, la fila sigue sin publicar y se reintenta
 * en la siguiente pasada.
 *
 * <p>La entrega es at-least-once: un mismo evento puede llegar dos veces (por
 * ejemplo, si el broker confirmo pero el commit de la BD fallo). Es inocuo
 * porque {@code TransactionFraudConsumer} ignora transacciones que ya no
 * estan en PENDING.
 */
@Component
public class TransactionOutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(TransactionOutboxRelay.class);

    private final TransactionOutboxRepository outboxRepository;
    private final KafkaTemplate<String, TransactionCreatedMessage> kafkaTemplate;
    private final TransactionTemplate transactionTemplate;
    private final TransactionOutboxProperties properties;

    public TransactionOutboxRelay(
            TransactionOutboxRepository outboxRepository,
            KafkaTemplate<String, TransactionCreatedMessage> kafkaTemplate,
            PlatformTransactionManager transactionManager,
            TransactionOutboxProperties properties
    ) {
        this.outboxRepository = outboxRepository;
        this.kafkaTemplate = kafkaTemplate;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${outbox.relay.poll-interval-ms:200}")
    public void relayScheduled() {
        try {
            relayPending();
        } catch (RuntimeException e) {
            // Si la BD no esta disponible no hay nada que hacer en esta pasada;
            // la siguiente lo vuelve a intentar.
            log.warn("Fallo la pasada del relay del outbox: {}", e.getMessage());
        }
    }

    /**
     * Publica un lote de eventos pendientes.
     *
     * @return cuantos eventos quedaron confirmados por el broker en esta pasada
     */
    public int relayPending() {
        Integer published = transactionTemplate.execute(status -> {
            List<TransactionOutboxEvent> batch = outboxRepository.lockUnpublishedBatch(properties.getBatchSize());
            if (batch.isEmpty()) {
                return 0;
            }

            // Se envia todo el lote antes de esperar los acks, para no pagar un
            // round-trip al broker por evento.
            List<CompletableFuture<SendResult<String, TransactionCreatedMessage>>> sends = batch.stream()
                    .map(this::send)
                    .toList();

            Instant now = Instant.now();
            int confirmed = 0;
            for (int i = 0; i < batch.size(); i++) {
                TransactionOutboxEvent event = batch.get(i);
                try {
                    sends.get(i).get(properties.getSendTimeoutMs(), TimeUnit.MILLISECONDS);
                    event.markPublished(now);
                    confirmed++;
                } catch (ExecutionException e) {
                    recordFailure(event, e.getCause());
                } catch (TimeoutException e) {
                    recordFailure(event, e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    recordFailure(event, e);
                }
            }
            return confirmed;
        });

        return published != null ? published : 0;
    }

    private CompletableFuture<SendResult<String, TransactionCreatedMessage>> send(TransactionOutboxEvent event) {
        try {
            return kafkaTemplate.send(
                    TransactionKafkaConfig.TRANSACTIONS_TOPIC,
                    event.getTransactionId().toString(),
                    new TransactionCreatedMessage(event.getTransactionId())
            );
        } catch (RuntimeException e) {
            // send() puede fallar de forma sincrona (p. ej. sin metadata del broker).
            return CompletableFuture.failedFuture(e);
        }
    }

    private void recordFailure(TransactionOutboxEvent event, Throwable error) {
        event.recordFailure(error);
        log.warn("No se pudo publicar la transaccion {} en Kafka (intento {}); se reintentara: {}",
                event.getTransactionId(), event.getAttempts(), error.toString());
    }
}
