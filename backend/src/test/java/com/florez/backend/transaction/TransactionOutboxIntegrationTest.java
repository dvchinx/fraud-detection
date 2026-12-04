package com.florez.backend.transaction;

import com.florez.backend.TestcontainersConfiguration;
import com.florez.backend.user.User;
import com.florez.backend.user.UserRepository;
import com.florez.backend.user.UserRole;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Reproduce el escenario del issue: la transaccion PENDING y su evento quedan
 * commiteados, pero el proceso "muere" antes de enviar nada a Kafka. Aqui no
 * se llama a la API ni a Kafka: solo existen las filas en la BD, como las
 * encontraria una instancia que arranca despues del crash.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = "ml.service.url=http://localhost:9")
class TransactionOutboxIntegrationTest {

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private TransactionRepository transactionRepository;

    @Autowired
    private TransactionOutboxRepository outboxRepository;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Test
    void committedPendingTransaction_isEvaluatedEvenIfNothingWasEverSentToKafka() {
        User user = new User();
        user.setEmail("outbox-" + UUID.randomUUID() + "@example.com");
        user.setPasswordHash("unused");
        user.setFullName("Outbox User");
        user.setRole(UserRole.USER);
        User savedUser = userRepository.save(user);

        UUID transactionId = transactionTemplate.execute(status -> {
            Transaction transaction = new Transaction();
            transaction.setUser(savedUser);
            transaction.setAmount(new BigDecimal("15000"));
            transaction.setCurrency("USD");
            transaction.setMerchant("Amazon");
            transaction.setCountry("US");
            Transaction saved = transactionRepository.save(transaction);
            outboxRepository.save(new TransactionOutboxEvent(saved.getId()));
            return saved.getId();
        });

        Transaction evaluated = Awaitility.await()
                .atMost(Duration.ofSeconds(15))
                .pollInterval(Duration.ofMillis(100))
                .until(() -> transactionRepository.findById(transactionId).orElseThrow(),
                        transaction -> transaction.getStatus() != TransactionStatus.PENDING);

        assertEquals(TransactionStatus.BLOCKED, evaluated.getStatus());
        assertNotNull(evaluated.getDecidedAt());

        TransactionOutboxEvent event = outboxRepository.findByTransactionId(transactionId).orElseThrow();
        assertNotNull(event.getPublishedAt());
    }
}
