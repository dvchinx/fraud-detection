package com.florez.backend.transaction;

import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Cubre los casos que motivaron el outbox: un envio que falla o que tira
 * excepcion no puede dar el evento por publicado.
 */
class TransactionOutboxRelayTest {

    private TransactionOutboxRepository outboxRepository;
    private KafkaTemplate<String, TransactionCreatedMessage> kafkaTemplate;
    private TransactionOutboxRelay relay;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        outboxRepository = mock(TransactionOutboxRepository.class);
        kafkaTemplate = mock(KafkaTemplate.class);
        relay = new TransactionOutboxRelay(
                outboxRepository, kafkaTemplate, mock(PlatformTransactionManager.class), new TransactionOutboxProperties());
    }

    @Test
    void marksEventPublishedOnlyAfterBrokerAck() {
        TransactionOutboxEvent event = new TransactionOutboxEvent(UUID.randomUUID());
        when(outboxRepository.lockUnpublishedBatch(anyInt())).thenReturn(List.of(event));
        stubSend(event, acked());

        assertEquals(1, relay.relayPending());
        assertNotNull(event.getPublishedAt());
        assertEquals(1, event.getAttempts());
        assertNull(event.getLastError());
    }

    @Test
    void failedSendLeavesEventUnpublishedForRetry_withoutBlockingTheRestOfTheBatch() {
        TransactionOutboxEvent failing = new TransactionOutboxEvent(UUID.randomUUID());
        TransactionOutboxEvent ok = new TransactionOutboxEvent(UUID.randomUUID());
        when(outboxRepository.lockUnpublishedBatch(anyInt())).thenReturn(List.of(failing, ok));
        stubSend(failing, CompletableFuture.failedFuture(new TimeoutException("broker unreachable")));
        stubSend(ok, acked());

        assertEquals(1, relay.relayPending());

        assertNull(failing.getPublishedAt());
        assertEquals(1, failing.getAttempts());
        assertTrue(failing.getLastError().contains("broker unreachable"));

        assertNotNull(ok.getPublishedAt());
    }

    @Test
    void synchronousSendExceptionIsRecordedAsFailure() {
        TransactionOutboxEvent event = new TransactionOutboxEvent(UUID.randomUUID());
        when(outboxRepository.lockUnpublishedBatch(anyInt())).thenReturn(List.of(event));
        when(kafkaTemplate.send(any(), eq(event.getTransactionId().toString()), any()))
                .thenThrow(new IllegalStateException("producer closed"));

        assertEquals(0, relay.relayPending());
        assertNull(event.getPublishedAt());
        assertTrue(event.getLastError().contains("producer closed"));
    }

    @Test
    void emptyOutboxPublishesNothing() {
        when(outboxRepository.lockUnpublishedBatch(anyInt())).thenReturn(List.of());

        assertEquals(0, relay.relayPending());
    }

    private void stubSend(TransactionOutboxEvent event,
                          CompletableFuture<SendResult<String, TransactionCreatedMessage>> result) {
        when(kafkaTemplate.send(any(), eq(event.getTransactionId().toString()), any())).thenReturn(result);
    }

    @SuppressWarnings("unchecked")
    private static CompletableFuture<SendResult<String, TransactionCreatedMessage>> acked() {
        return CompletableFuture.completedFuture(mock(SendResult.class));
    }
}
