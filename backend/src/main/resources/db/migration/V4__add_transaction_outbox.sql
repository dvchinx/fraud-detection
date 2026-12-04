-- Outbox transaccional: el evento de "transaccion creada" se escribe en la
-- misma transaccion de BD que la fila PENDING, y un relay lo publica en Kafka
-- despues. Asi un crash entre el commit y el envio ya no pierde el evento.
CREATE TABLE transaction_outbox (
    id BIGSERIAL PRIMARY KEY,
    transaction_id UUID NOT NULL REFERENCES transactions(id) ON DELETE CASCADE,
    created_at TIMESTAMP NOT NULL DEFAULT now(),
    published_at TIMESTAMP,
    attempts INTEGER NOT NULL DEFAULT 0,
    last_error TEXT
);

-- El relay solo consulta las filas sin publicar; el indice parcial mantiene
-- ese sondeo barato aunque la tabla acumule historico.
CREATE INDEX idx_transaction_outbox_unpublished ON transaction_outbox (id) WHERE published_at IS NULL;

-- Recupera las transacciones que ya quedaron varadas en PENDING antes de
-- esta migracion: el relay las publicara en su primera pasada.
INSERT INTO transaction_outbox (transaction_id, created_at)
SELECT id, created_at FROM transactions WHERE status = 'PENDING' ORDER BY created_at;
