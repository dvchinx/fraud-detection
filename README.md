# Fraud Detection Platform

A **real-time transaction fraud detection** platform for the financial sector. It receives transactions, evaluates them against a configurable rule engine and an explainable ML model, and decides to **approve / block / flag for manual review**, always recording the reasoning behind each decision.

A portfolio project aimed at **Backend + AI** roles. The goal is to show more than code that runs: a robust backend architecture, configurable asynchronous flows, and a real integration of ML into a production-style system rather than a standalone notebook.

## Architecture

```mermaid
flowchart LR
    Client([Client]) -->|"POST /transactions<br/>202 Accepted"| API["Spring Boot API"]
    API -->|"status: PENDING<br/>+ outbox row (same tx)"| PG[("PostgreSQL")]
    PG -->|"outbox relay"| K{{"Kafka<br/>topic: transactions"}}
    K --> W["Consumer<br/>rule engine"]
    W -->|"velocity checks"| R[("Redis")]
    W -->|"POST /score"| ML["ML Service (FastAPI)<br/>LogisticRegression + SHAP"]
    W -->|"final status + explanation"| PG
    Client -->|"GET /transactions/{id}"| API
    Client -->|"GET /metrics/summary"| API
```

How a transaction flows through the system (asynchronously):

```mermaid
sequenceDiagram
    participant C as Client
    participant API as Spring Boot API
    participant DB as PostgreSQL
    participant K as Kafka
    participant W as Consumer (rules)
    participant R as Redis
    participant ML as ML Service

    C->>API: POST /transactions (JWT)
    API->>DB: INSERT status=PENDING + outbox row (one transaction)
    API-->>C: 202 Accepted
    API->>DB: relay locks unpublished outbox rows
    API->>K: TransactionCreatedMessage (waits for broker ack)
    API->>DB: mark outbox row as published
    K->>W: consume
    W->>R: user velocity check
    W->>DB: user's previous transaction (geo)
    W->>ML: POST /score
    ML-->>W: riskScore + SHAP values
    W->>DB: final status + reason + ruleOutcomes + SHAP
    C->>API: GET /transactions/{id}
    API-->>C: decision + full explanation
```

1. `POST /transactions` with a valid JWT. The request is validated and the owning user is looked up.
2. The transaction is persisted right away with `status: PENDING` and the API responds **`202 Accepted`**, so ingestion is decoupled from evaluation.
3. In the same database transaction, an event is written to an **outbox** table. A background relay publishes it to the `transactions` Kafka topic and marks it as published only once the broker acknowledges it (see [Delivery guarantees](#delivery-guarantees)).
4. A separate **consumer** reads the event and evaluates the transaction against the rule engine: `HighAmountRule`, `VelocityRule`, `GeoMismatchRule` and `MlScoringRule` (which asks the ML service for a risk score). It updates `status`, `reason` and the structured explanation in Postgres. No decision is silent, approvals included.
5. The client calls `GET /transactions/{id}` to see the final result once it has been processed.

## Delivery guarantees

Saving the transaction and publishing to Kafka are two different systems, so they cannot share one commit. If the API published to Kafka right after the database commit, a crash, a redeploy or a broker outage at that moment would leave the transaction `PENDING` forever with nothing to pick it up again.

The API uses the **transactional outbox** pattern instead:

- `POST /transactions` inserts the `PENDING` transaction and a row in `transaction_outbox` **in the same database transaction**. Either both exist or neither does.
- `TransactionOutboxRelay` runs every `outbox.relay.poll-interval-ms` (200 ms by default). It locks a batch of unpublished rows with `FOR UPDATE SKIP LOCKED`, so several API instances can run it at once without sending the same row twice, sends the batch to Kafka and **waits for the broker ack** before setting `published_at`.
- A failed or timed-out send leaves the row unpublished, increments `attempts`, stores `last_error`, and is retried on the next pass. If the process dies at any point, the next instance to start finds the row still unpublished.
- Delivery is **at-least-once**: an event can occasionally reach Kafka twice (for example, the broker acks but the database update fails). That is harmless because `TransactionFraudConsumer` ignores transactions that are no longer `PENDING`.

The cost is up to one poll interval of extra decision latency, which `outbox.relay.poll-interval-ms` controls.

## Tech stack

- **Backend:** Java 21 + Spring Boot 4.1 (Web, Data JPA, Security, Validation, Data Redis)
- **Database:** PostgreSQL, with versioned migrations via Flyway
- **Cache:** Redis (velocity checks for the rule engine)
- **Messaging:** Kafka, `transactions` topic, decoupling ingestion from rule engine evaluation; events go through a transactional outbox so none are lost between the database commit and the publish
- **Authentication:** custom JWT (`jjwt`), BCrypt-hashed passwords
- **Containers:** Docker + docker-compose for Postgres, Redis, Kafka, the ML service and (with the `full` profile) the API itself
- **Testing:** JUnit 5 + Testcontainers (real Postgres, Redis and Kafka in integration tests)
- **Observability:** Spring Actuator + Micrometer (Prometheus registry), structured JSON logs inside the container
- **ML service:** Python + FastAPI, `scikit-learn` (interpretable LogisticRegression) + `shap` for explainability, trained on a real fraud dataset from Hugging Face (see [`ml/`](ml/))

## Repository layout

```
backend/    Spring Boot: REST API, rule engine, persistence
ml/         ML service (FastAPI) + training + validation/load scripts
CLAUDE.md   Project architecture and conventions guide
```

Inside `backend/`, packages are organized by **domain** rather than by technical layer:

```
auth/          registration, login, JWT, Security configuration
user/          user entity and its CRUD
transaction/   transaction entity, DTOs, endpoints, transactional outbox + Kafka relay
fraud/         rule engine (HighAmountRule, VelocityRule, GeoMismatchRule, MlScoringRule)
metrics/       business metrics dashboard
common/        centralized error handling (@ControllerAdvice)
```

## Running locally

Requirements: Java 21, Docker.

### Option A: full stack in containers

Everything, including the API, starts with a single command, no local Java install needed:

```bash
cd backend
docker-compose --profile full up -d --build
```

### Option B: infrastructure in Docker, API on the host

The most convenient setup for development, since you can rebuild and debug the API without rebuilding images:

```bash
cd backend

# Start Postgres, Redis, Kafka and the ML service (FastAPI)
docker-compose up -d

# Run the app (the defaults in application.properties already match
# docker-compose, so no .env file is needed for local development)
./mvnw spring-boot:run
```

Either way, the API is available at `http://localhost:8080` (open it in a browser for the [dashboard](#web-dashboard)) and the ML service at `http://localhost:8000` (`GET /health`, `POST /score`). Kafka exposes two listeners: `kafka:19092` for container-to-container traffic and `localhost:9092` for clients on the host (the locally run API and the `ml/` scripts), so both options work without touching any configuration.

### Running the tests

```bash
./mvnw test
```

Docker must be running: the tests start real Postgres, Redis and Kafka instances via Testcontainers (no mocks). The suite covers:

- **End-to-end integration** of the asynchronous pipeline: ingestion → outbox → Kafka → rule engine → persisted decision (`TransactionControllerTest`).
- **Outbox recovery**: a `PENDING` transaction committed with its outbox row but never sent to Kafka, as after a crash, still gets evaluated (`TransactionOutboxIntegrationTest`); failed or throwing sends stay unpublished for retry (`TransactionOutboxRelayTest`).
- **ML service happy path** against an HTTP stub, checking that the score and SHAP values are persisted and that the decision comes from the model (`MlScoringIntegrationTest`). The other tests run without the ML service, which exercises the *fail-open* behavior.
- **Rule engine in isolation**, without a Spring context (`FraudEvaluationServiceTest`): severity precedence, the justification behind every decision, and per-rule traceability.
- **Metrics dashboard**, including the false positive calculation over confirmed ground truth (`MetricsControllerTest`).

## Observability

- `GET /actuator/health`: public, used by the docker-compose healthchecks.
- `GET /actuator/metrics` and `GET /actuator/prometheus`: behind the JWT, like the rest of the API. In a real deployment they would live on a separate, non-public management port.
- Inside the container, logs are emitted as **JSON** (ECS format, via `LOGGING_STRUCTURED_FORMAT_CONSOLE`), ready for an ELK-style collector; locally they stay human-readable.

## Endpoints

| Method | Path | Description | Auth |
|---|---|---|---|
| GET | `/` | [Web dashboard](#web-dashboard) (static shell; data is fetched with the JWT) | No |
| POST | `/auth/register` | Register a user | No |
| POST | `/auth/login` | Log in, returns a JWT | No |
| GET | `/users/{id}` | User details | Yes |
| GET | `/users` | List users | Yes |
| DELETE | `/users/{id}` | Delete a user | Yes |
| POST | `/transactions` | Create a transaction. Responds `202 Accepted` with `status: PENDING`; evaluation happens asynchronously (see `GET /transactions/{id}`) | Yes |
| GET | `/transactions/{id}` | Transaction details, including its explanation (triggered rules + SHAP) | Yes |
| GET | `/transactions?userId=` | List transactions (filterable by user) | Yes |
| PATCH | `/transactions/{id}/confirmed-fraud` | Record the actual outcome of the investigation (`{"confirmedFraud": true\|false}`), used as ground truth for the false positive/negative metrics | Yes |
| GET | `/metrics/summary` | Business metrics dashboard: decision distribution, latency, average risk score, per-rule trigger counts, and precision/recall over confirmed transactions | Yes |

### Quick example

```bash
curl -X POST http://localhost:8080/auth/register \
  -H "Content-Type: application/json" \
  -d '{"email":"demo@example.com","password":"password123","fullName":"Demo User"}'

TOKEN=$(curl -s -X POST http://localhost:8080/auth/login \
  -H "Content-Type: application/json" \
  -d '{"email":"demo@example.com","password":"password123"}' | jq -r .token)

TX_ID=$(curl -s -X POST http://localhost:8080/transactions \
  -H "Content-Type: application/json" -H "Authorization: Bearer $TOKEN" \
  -d '{"userId":"<user-id>","amount":15000,"currency":"USD","merchant":"Amazon","country":"US"}' | jq -r .id)
# -> "status": "PENDING" (accepted, not evaluated yet)

sleep 2   # give the rule engine consumer time to process it

curl http://localhost:8080/transactions/$TX_ID -H "Authorization: Bearer $TOKEN"
# -> "status": "BLOCKED", "reason": "Monto 15000 supera el umbral de bloqueo 10000"
```

## Rule engine

The rule engine runs **asynchronously**, triggered by the Kafka consumer (`TransactionFraudConsumer`) when it receives the event for a new transaction, not on the HTTP request thread. Thresholds are configurable in `application.properties` (`fraud.rules.*`), with no code changes needed:

| Rule | What it checks | Default threshold |
|---|---|---|
| `HighAmountRule` | Transaction amount | `> 1000` → review, `> 10000` → block |
| `VelocityRule` | Transactions by the same user within a time window (Redis) | `> 5` in `300s` → review |
| `GeoMismatchRule` | Country differs from the user's previous transaction | any change → review |
| `MlScoringRule` | Risk score returned by the [ML service](#ml-service-ml) | `>= 0.5` → review, `>= 0.85` → block |

If no rule is triggered, the transaction is `APPROVED` with the reason `"Ninguna regla activada"` ("no rule triggered"). Every decision, including approvals, carries a justification.

`MlScoringRule` is **fail-open**: if the ML service does not respond in time (configurable timeout, 2s by default) or is down, a `WARN` is logged and that rule simply does not contribute to the decision. It neither blocks the asynchronous pipeline nor breaks the evaluation of the other rules.

## Explainability and traceability

No decision is silent. Besides the human-readable `reason`, each transaction persists a structured explanation so it can be audited or consumed programmatically:

- `ruleOutcomes`: the business rules that were triggered (`rule`, `severity`, `reason`).
- `mlRiskScore`, `mlModelVersion`, `mlBaseValue`, `mlTopFactors`: the ML model's score, its version, the base value (the model's average log-odds) and the features with the largest **SHAP** contribution to the result.
- `decidedAt`: when the evaluation finished, which makes it possible to compute decision latency (`decidedAt - createdAt`).

`GET /transactions/{id}` returns all of this. Example (a transaction blocked by both the amount rule and the model):

```json
{
  "status": "BLOCKED",
  "reason": "Monto 15000 supera el umbral de bloqueo 10000; Modelo ML (logreg-v1) score=1.00 supera el umbral de bloqueo 0.85",
  "ruleOutcomes": [
    { "rule": "HighAmountRule", "severity": "BLOCK", "reason": "Monto 15000 supera el umbral de bloqueo 10000" },
    { "rule": "MlScoringRule", "severity": "BLOCK", "reason": "Modelo ML (logreg-v1) score=1.00 supera el umbral de bloqueo 0.85" }
  ],
  "mlRiskScore": 1.0,
  "mlModelVersion": "logreg-v1",
  "mlBaseValue": -0.94,
  "mlTopFactors": [
    { "feature": "amount", "contribution": 168.27 },
    { "feature": "log_amount", "contribution": -2.63 }
  ]
}
```

## Web dashboard

Opening `http://localhost:8080` serves a dashboard built on top of the API itself. It is a single static page (`backend/src/main/resources/static/index.html`) served by Spring Boot: **no build step, no external dependencies, no CDN**, just plain HTML, CSS and JS, to avoid pulling a frontend toolchain into a Backend + AI project.

You sign in with any API user (`POST /auth/register` if you don't have one yet), and it shows:

- **KPIs**: evaluated transactions, mean and p95 decision latency, average risk score, and false positives.
- **Decision distribution**: a stacked bar using the semantic status palette (approved / review / blocked), with an icon and label in addition to color.
- **Most triggered rules**: horizontal bars, single series.
- **Recent transactions**: selecting a row opens its explanation, with the rules that were triggered and a **diverging chart of SHAP values** (red pushes toward fraud, blue against it) relative to the model's `baseValue`.

A few implementation details worth noting: the HTML shell is public but **all data is fetched with the JWT** (`/metrics/summary` and `/transactions` still return 401 without a token); labels inside bars are measured before rendering and omitted when they don't fit, instead of being clipped; every chart has a table equivalent; and dark mode follows the system setting.

## Business metrics dashboard

`GET /metrics/summary` aggregates, over all evaluated transactions:

- `statusCounts`: decision distribution (`APPROVED` / `REVIEW` / `BLOCKED` / `PENDING`).
- `avgDecisionLatencyMs` / `p95DecisionLatencyMs`: decision time of the asynchronous pipeline.
- `avgMlRiskScore`: average risk score returned by the model.
- `ruleTriggerCounts`: how many times each rule was triggered.
- `fraudDetection`: the system's false positives / false negatives / precision / recall, computed **only over transactions with confirmed ground truth** via `PATCH /transactions/{id}/confirmed-fraud` (simulating the outcome of an investigation or a confirmed chargeback; without that label there is no honest way to know whether a decision was correct).

## ML service (`ml/`)

A Python + FastAPI microservice, separate from the Java backend (it runs in its own process/container), exposing:

- `POST /score`: takes `{ amount, merchant, country, timestamp }` and returns `{ riskScore, modelVersion, baseValue, topFactors }`. `topFactors` are the features with the highest **SHAP value** (`shap.LinearExplainer`) for that score. This is not a heuristic ranking but the exact attribution of each feature to the model's log-odds, with `baseValue` as the starting point (the model's average log-odds), so that `baseValue + Σ shap_values ≈ model score` can be verified.
- `GET /health`: health check.

**Model:** an interpretable `LogisticRegression` (`class_weight="balanced"`) inside a `Pipeline` with `StandardScaler`, trained on the real [`pointe77/credit-card-transaction`](https://huggingface.co/datasets/pointe77/credit-card-transaction) dataset (the same one used by `validate_backend.py`), using the dataset's own `train`/`test` splits. Current metrics (see `ml/model/metadata.json`): ROC-AUC ≈ 0.84, fraud recall ≈ 0.71.

**Explainability:** `shap.LinearExplainer` runs on the classifier (not on the full pipeline), so it works directly in the scaled feature space. The explainer's background is a zero vector: since `StandardScaler` centers the training mean at 0 by construction, this is exactly equivalent to using the real training mean as the reference, without committing a sample of the dataset. The result (`baseValue` + per-feature contributions) lives in the same space as `LogisticRegression.decision_function` (log-odds), so it is mathematically consistent with the returned `riskScore`.

**Known design limitation (train/serve parity):** the backend's `POST /transactions` only captures `amount`, `merchant`, `country` and `currency`, not the category, geolocation or demographics present in the full dataset. To avoid training on columns that will never exist in production, model v1 only uses **features reproducible in real time**: the amount and features derived from the timestamp (`log_amount`, `hour_of_day`, `day_of_week`, `is_weekend`). Enriching the model with the signals already computed by `VelocityRule`/`GeoMismatchRule` is a natural next step.

```bash
cd ml

# Serve the already-trained model (committed under ml/model/)
.venv/Scripts/pip install -r requirements.txt   # Linux/Mac: .venv/bin/pip
.venv/Scripts/uvicorn service.main:app --port 8000   # Linux/Mac: .venv/bin/uvicorn

# Retrain (downloads the dataset from Hugging Face, overwrites ml/model/)
.venv/Scripts/pip install -r requirements-train.txt
.venv/Scripts/python train_model.py
```

The `Dockerfile` in `ml/` builds the *serving* image (only `requirements.txt`, without the training dependencies), which is the one `docker-compose.yml` uses.

## Validation with a real dataset (`ml/`)

A Python script ([`ml/validate_backend.py`](ml/validate_backend.py)) takes a sample of the [`pointe77/credit-card-transaction`](https://huggingface.co/datasets/pointe77/credit-card-transaction) dataset (Hugging Face) and sends it to the real API, to check that the data model handles real-world transactions. The same dataset is reused to train the ML model (see [ML service](#ml-service-ml)).

```bash
cd ml
python -m venv .venv
.venv/bin/pip install -r requirements.txt        # Windows: .venv\Scripts\pip install -r requirements.txt
SAMPLE_SIZE=200 .venv/bin/python validate_backend.py   # Windows: .venv\Scripts\python validate_backend.py
```

## Load simulation (`ml/generate_load.py`)

A second script ([`ml/generate_load.py`](ml/generate_load.py)) generates synthetic traffic against the real API to demonstrate the asynchronous pipeline end to end (ingestion via `202 Accepted`, decoupled from rule engine evaluation through Kafka). It reuses a small pool of users so it can trigger `VelocityRule` and `GeoMismatchRule`, which depend on repeated activity per user, and injects a configurable fraction of deliberately anomalous transactions.

```bash
cd ml
.venv/bin/python generate_load.py --rate 10 --duration 30 --users 10 --anomaly-ratio 0.1
# or, with a fixed count instead of a duration:
.venv/bin/python generate_load.py --rate 20 --count 500
```

When it finishes, it prints the throughput actually achieved and, after a short wait, the final `status` distribution (`APPROVED` / `REVIEW` / `BLOCKED`) over a sample of the submitted transactions, showing that the async pipeline did resolve the decisions.

## License

[GPL-3.0](LICENSE): any distribution of the code (or derivative works) must remain open source under the same license.
