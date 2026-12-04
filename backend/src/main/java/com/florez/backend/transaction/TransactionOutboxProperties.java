package com.florez.backend.transaction;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "outbox.relay")
public class TransactionOutboxProperties {

    /** Pausa entre pasadas del relay; acota la latencia extra que agrega el outbox. */
    private long pollIntervalMs = 200;

    /** Maximo de eventos que se bloquean y publican por pasada. */
    private int batchSize = 100;

    /** Cuanto se espera el ack del broker por evento antes de dejarlo para la proxima pasada. */
    private long sendTimeoutMs = 5000;

    public long getPollIntervalMs() {
        return pollIntervalMs;
    }

    public void setPollIntervalMs(long pollIntervalMs) {
        this.pollIntervalMs = pollIntervalMs;
    }

    public int getBatchSize() {
        return batchSize;
    }

    public void setBatchSize(int batchSize) {
        this.batchSize = batchSize;
    }

    public long getSendTimeoutMs() {
        return sendTimeoutMs;
    }

    public void setSendTimeoutMs(long sendTimeoutMs) {
        this.sendTimeoutMs = sendTimeoutMs;
    }
}
