# LIaRCAS

LIaRCAS stands for Log Ingestion and Root Cause Analysis System.

It is a backend platform for collecting structured logs from distributed services, enriching them with tenant context, streaming them through Kafka, and storing them in Elasticsearch so they can later be queried and analyzed.

The long-term goal is to add an AI-assisted Root Cause Analysis layer using LangGraph. That RCA layer is planned, but not implemented yet. The current repository already provides the ingestion and processing pipeline that RCA will build on.

## What This Project Is

LIaRCAS is not a website or an end-user product UI.

It is an infrastructure-style backend system that other services talk to over HTTP.

Typical usage looks like this:

1. A microservice sends a structured error log to LIaRCAS.
2. LIaRCAS authenticates the caller with an API key.
3. LIaRCAS resolves the tenant from that API key.
4. The log is published to Kafka.
5. A processing service consumes the log and stores it in Elasticsearch.
6. A future RCA service will analyze stored logs and return likely root causes.

## Current Status

Implemented today:

- Multi-module Maven project with shared models
- Log ingestion service built with Spring Boot
- API-key based authentication on the ingestion endpoint
- Tenant resolution from API key
- Kafka-based decoupling between ingestion and processing
- Log processing service that persists events to Elasticsearch, tenant-scoped by index
- Root cause service exposing a tenant-scoped, read-only `GET /logs` query API
- Docker Compose setup for local bring-up
- End-to-end smoke test script with Docker
- Unit and integration tests run in CI

Planned next:

- Request validation hardening
- Actuator and metrics
- Environment profiles and stronger production configuration
- Error handling and resilience improvements
- Security hardening for production deployments
- LangGraph-based RCA engine
- Dashboard UI for incident and RCA viewing

## Architecture

```text
Client Service / Log Appender
				|
				v
log-ingestion-service
	- REST API
	- API key authentication
	- tenant resolution
	- message enrichment
				|
				v
Kafka topic: raw-logs
				|
				v
log-processing-service
	- Kafka consumer
	- transforms LogEvent -> LogEventDocument
	- persists to Elasticsearch
				|
				v
Elasticsearch
				|
				v
root-cause-service
	- REST API: tenant-scoped GET /logs query endpoint
	- API key authentication (same model as ingestion)
	- planned RCA API layer
	- planned LangGraph integration
```

## Repository Structure

```text
LIaRCAS/
├── common-models/
├── log-ingestion-service/
├── log-processing-service/
├── root-cause-service/
├── .github/workflows/
├── docker-compose.yaml
├── pom.xml
├── mvnw
├── mvnw.cmd
└── runThis.ps1
```

## Modules

### common-models

Shared Java classes used across services.

Current key model:

- `LogEvent`: the structured log payload that moves from ingestion to Kafka to processing

### log-ingestion-service

Responsibilities:

- Exposes `POST /logs`
- Requires an API key header
- Resolves the tenant from the configured API key mapping
- Prevents clients from spoofing tenantId
- Generates `id` and `timestamp` if the client does not provide them
- Publishes the final log event to Kafka topic `raw-logs`

### log-processing-service

Responsibilities:

- Consumes messages from Kafka topic `raw-logs`
- Maps incoming `LogEvent` objects into Elasticsearch documents
- Persists them to a tenant-scoped index (`liarcas-logs-{tenantId}` by default)

### root-cause-service

Responsibilities today:

- Exposes `GET /logs`: a tenant-scoped, paginated, filterable read API over stored logs
- Requires the same API key header as ingestion; the tenant is always resolved from the authenticated caller, never from request input
- Health endpoint

Planned responsibilities:

- Run RCA workflows
- Expose RCA APIs such as analysis trigger and report retrieval
- Integrate with a LangGraph-based AI agent workflow

## Technology Stack

- Java 21
- Spring Boot 3.4.1
- Maven multi-module build
- Spring Web
- Spring Security
- Spring for Apache Kafka
- Spring Data Elasticsearch
- Kafka
- Elasticsearch
- Docker and Docker Compose
- GitHub Actions for CI

Planned for RCA:

- Python service for LangGraph workflows
- LLM-backed hypothesis generation
- anomaly detection and temporal correlation steps
- optional dashboard frontend

## Authentication Model

Both the ingestion endpoint and the log query endpoint are protected with an API key.

Current behavior:

- Client sends `X-API-Key`
- LIaRCAS matches the key against configured clients
- A tenant is resolved from that client configuration
- On ingestion, the server overwrites any tenantId sent by the caller
- On query, the tenant used to select which logs are visible always comes from the
  resolved API key - there is no request parameter that can select a different tenant

This ensures the caller cannot submit logs on behalf of another tenant, or read another
tenant's logs, simply by changing the request.

Example auth configuration:

```yaml
liarcas:
	auth:
		header-name: X-API-Key
		clients:
			- client-id: local-dev-client
				api-key: local-dev-api-key
				tenant-id: tenant-001
```

## Log Query API

`root-cause-service` exposes a read-only, tenant-scoped API for querying stored logs.

### `GET /logs`

Requires the `X-API-Key` header. Tenant scope is always derived from the authenticated
API key; it cannot be overridden or supplied by the caller.

Query parameters (all optional):

| Parameter     | Type                | Description                                        |
|---------------|---------------------|----------------------------------------------------|
| `serviceName` | string              | Exact match on the originating service name        |
| `level`       | string              | Log level, case-insensitive (TRACE, DEBUG, INFO, WARN, ERROR, FATAL) |
| `from`        | ISO-8601 timestamp  | Inclusive lower bound on `timestamp`                |
| `to`          | ISO-8601 timestamp  | Inclusive upper bound on `timestamp`                |
| `page`        | integer, default 0  | Zero-based page index                               |
| `size`        | integer, default 20 | Page size, 1-200                                    |

Results are sorted by `timestamp` descending. `totalElements` is exact.

Pagination limit: `(page + 1) * size` must not exceed 10,000 (Elasticsearch's default
result window). To read further back, narrow the `from`/`to` range instead of paging deeper.

Ingestion stores `level` in upper case, so `level=error` and `level=ERROR` return the same results.

Example request:

```bash
curl -G http://localhost:8083/logs \
	-H "X-API-Key: local-dev-api-key" \
	--data-urlencode "serviceName=payment-service" \
	--data-urlencode "level=ERROR" \
	--data-urlencode "from=2026-01-01T00:00:00Z" \
	--data-urlencode "to=2026-01-02T00:00:00Z" \
	--data-urlencode "page=0" \
	--data-urlencode "size=20"
```

Example response (`200 OK`):

```json
{
	"content": [
		{
			"id": "log-abc-123",
			"serviceName": "payment-service",
			"component": "db-client",
			"environment": "prod",
			"serviceVersion": "1.4.2",
			"instanceId": "payment-pod-7",
			"traceId": "trace-abc-123",
			"level": "ERROR",
			"message": "Database timeout",
			"exceptionType": "SQLTransientConnectionException",
			"stackTraceHash": "sth-9f8c2d",
			"timestamp": "2026-01-01T12:34:56Z"
		}
	],
	"page": 0,
	"size": 20,
	"totalElements": 1,
	"totalPages": 1
}
```

Example error response for an invalid filter (`400 Bad Request`):

```json
{
	"type": "urn:liarcas:problem:invalid-query",
	"title": "Invalid log query",
	"status": 400,
	"detail": "level must be one of [TRACE, DEBUG, INFO, WARN, ERROR, FATAL]",
	"instance": "/logs"
}
```

Example error response for a malformed parameter such as `from=yesterday` or `page=abc` (`400 Bad Request`):

```json
{
	"type": "urn:liarcas:problem:malformed-parameter",
	"title": "Malformed query parameter",
	"status": 400,
	"detail": "Parameter 'from' has an invalid value.",
	"instance": "/logs"
}
```

Error summary:

| Status | `type`                                    | Cause |
|--------|-------------------------------------------|-------|
| 400    | `urn:liarcas:problem:invalid-query`       | invalid `level`, `page < 0`, `size` outside 1-200, result window exceeded, `from` after `to` |
| 400    | `urn:liarcas:problem:malformed-parameter` | non-numeric `page`/`size`, unparsable `from`/`to` |
| 401    | (empty body)                              | missing or unknown API key |

A tenant with no stored logs yet gets `200 OK` with an empty `content` array and `totalElements: 0`.

### Tenant isolation

A caller authenticated for `tenant-001` cannot retrieve `tenant-002`'s records, whatever filters it sends:

1. The tenant comes only from the API key (`TenantPrincipal`). The endpoint never reads a
   `tenantId` parameter, so `?tenantId=tenant-002` is ignored.
2. The Elasticsearch index is derived from that tenant (`liarcas-logs-{tenantId}`), so the
   search never touches another tenant's index.
3. Every query also filters on the exact `tenantId` term. This covers tenant IDs that
   sanitize to the same index name (for example `tenant-x` and `TENANT-X`).

These rules are covered by `LogQueryControllerTest`, `LogQueryServiceTest`, and `LogQueryServiceIT`, and checked end to end by `runThis.ps1`.

## Log Event Shape

Current fields supported by `LogEvent`:

- `id`
- `tenantId`
- `serviceName`
- `component`
- `environment`
- `serviceVersion`
- `instanceId`
- `traceId`
- `level`
- `message`
- `exceptionType`
- `stackTraceHash`
- `timestamp`

Example request:

```json
{
	"serviceName": "payment-service",
	"component": "db-client",
	"environment": "prod",
	"serviceVersion": "1.4.2",
	"instanceId": "payment-pod-7",
	"traceId": "trace-abc-123",
	"level": "ERROR",
	"message": "Database timeout",
	"exceptionType": "SQLTransientConnectionException",
	"stackTraceHash": "sth-9f8c2d"
}
```

Server-managed behavior:

- `tenantId` is resolved from the API key
- `id` is generated if omitted
- `timestamp` is generated if omitted

### Field limits

To protect the platform from oversized payloads the ingestion API enforces the following limits on string fields (requests exceeding these limits will return HTTP 400 with field-specific validation errors):

- `serviceName`: 100
- `component`: 100
- `environment`: 50
- `serviceVersion`: 50
- `instanceId`: 100
- `traceId`: 128
- `level`: 10 (allowed values: TRACE, DEBUG, INFO, WARN, ERROR, FATAL)
- `message`: 10000
- `exceptionType`: 200
- `stackTraceHash`: 128

These limits are chosen to keep metadata small while allowing `message` to remain large enough for typical error payloads.

### Request size limit

In addition to field-level validation, the ingestion API enforces a maximum request body size to protect the service from oversized payloads:

- **Default maximum request size**: 1 MB (1,048,576 bytes)
- **Configurable via property**: `liarcas.request.max-size` (in bytes)
- **Configurable via environment variable**: `LIARCAS_REQUEST_MAX_SIZE`

Requests exceeding this limit return HTTP 413 Payload Too Large before the request body is deserialized, which prevents wasting memory and CPU on very large payloads.

**Production deployment note**: This application-level size check is an inner guardrail. For production deployments, it is strongly recommended to enforce request size limits at the reverse proxy, API gateway, or ingress controller layer as well. This provides:

- Faster rejection of oversized requests before they reach the application
- Protection against denial-of-service attacks
- Centralized request size policy management across all services

Example Nginx configuration for request size limits:

```nginx
client_max_body_size 1m;
```

Example Kubernetes Ingress annotation:

```yaml
nginx.ingress.kubernetes.io/proxy-body-size: 1m
```

## Local Development

### Prerequisites

For the easiest local experience:

- Git
- Docker Desktop or another Docker runtime with Compose support

If you want to build and test outside Docker as well:

- Java 21

## Running the Stack

### Option 1: Recommended local bring-up

On Windows PowerShell:

```powershell
.\runThis.ps1
```

What this script does:

- builds Docker images
- starts Kafka, Elasticsearch, and the application services
- waits for the services to become reachable
- posts a sample log through the ingestion API
- verifies the log was stored in Elasticsearch
- posts a log as a second tenant and checks, through `GET /logs`, that neither tenant can
  see the other's logs (even with a spoofed `tenantId` parameter)
- checks the query filters, pagination, `401` without a key, and `400` for an invalid level

Compose sets up two development API keys for the ingestion and query services:

| API key               | Tenant       |
|-----------------------|--------------|
| `local-dev-api-key`   | `tenant-001` |
| `local-dev-api-key-2` | `tenant-002` |

They are set with indexed variables (`LIARCAS_AUTH_CLIENTS_<n>_APIKEY`, `..._CLIENTID`,
`..._TENANTID`), which replace the single default client from `application.yml`.

### Option 2: Start with Docker Compose directly

```bash
docker compose up -d --build
```

Current containers included in Compose:

- Zookeeper
- Kafka
- Elasticsearch
- Kafka topic initialization helper
- log-ingestion-service
- log-processing-service
- root-cause-service

## Local Endpoints

When the Docker Compose stack is running locally:

- Ingestion API: `http://localhost:8081/logs`
- Ingestion health: `http://localhost:8081/health`
- Processing health: `http://localhost:8082/health`
- Log query API: `http://localhost:8083/logs`
- Root cause service health: `http://localhost:8083/health`
- Elasticsearch: `http://localhost:9200`
- Kafka external listener: `localhost:9092`

## Example API Call

```bash
curl -X POST http://localhost:8081/logs \
	-H "X-API-Key: local-dev-api-key" \
	-H "Content-Type: application/json" \
	-d '{
		"serviceName": "payment-service",
		"component": "db-client",
		"environment": "prod",
		"serviceVersion": "1.4.2",
		"instanceId": "payment-pod-7",
		"traceId": "trace-abc-123",
		"level": "ERROR",
		"message": "Database timeout",
		"exceptionType": "SQLTransientConnectionException",
		"stackTraceHash": "sth-9f8c2d"
	}'
```

Expected behavior:

- request is authenticated using the API key
- tenantId is set by the server
- event is published to Kafka
- processing service stores the document in Elasticsearch

## Build and Test

Run the full Maven verification build:

On Linux or macOS:

```bash
./mvnw -B verify
```

On Windows PowerShell:

```powershell
.\mvnw.cmd -B verify
```

Integration tests (`*IT.java`) use Testcontainers and need a running Docker engine.
The parent POM pins Testcontainers 1.21.4 because the version managed by Spring Boot
3.4.1 cannot talk to Docker Engine 29+.

Current CI behavior (`.github/workflows/ci.yml`, on pull requests, pushes to `main`, and manual runs):

- `./mvnw -B verify`: unit tests plus Testcontainers integration tests for all modules
- `docker compose build`: builds the ingestion, processing, and root-cause images
- `./runThis.ps1 -NoBuild`: end-to-end validation, including the tenant-scoped log query API
- on failure: uploads test reports and Docker Compose logs as workflow artifacts
- always tears the stack down; superseded runs for the same branch are cancelled

## Current Limitations

These are known and expected at the current stage of the project:

- no dashboard UI yet
- root-cause-service exposes a log query API, but RCA workflows are not implemented yet
- request validation still needs hardening
- local Docker setup is development-oriented, not production-secure
- health endpoints are custom and will later move to actuator-based health checks

## RCA Vision

The long-term direction is for LIaRCAS to evolve from a logging pipeline into an AI-assisted RCA platform.

Planned RCA capabilities:

- retrieve incident logs for a time window and tenant
- cluster repeated errors and extract patterns
- detect anomalies in error rates and service behavior
- correlate failures across services over time
- generate ranked root-cause hypotheses
- expose RCA reports through an API
- support a future dashboard for incidents and RCA visualization

Recommended implementation direction:

- keep ingestion and processing in Java/Spring Boot
- build the RCA engine as a dedicated Python service using LangGraph
- use the existing root-cause-service as the API-facing boundary or orchestration layer

## Who This Project Is For

LIaRCAS is useful as:

- a portfolio project showing distributed systems design
- a practical example of Kafka plus Elasticsearch integration
- a base platform for multi-tenant log ingestion
- a future showcase for AI-agent driven root cause analysis
- a starting point for an internal engineering observability product

## Roadmap Summary

Short-term priorities:

- request validation and input safety
- tenant-scoped storage
- actuator and metrics
- configuration profiles
- resilience and DLQ handling
- production security hardening

Medium-term priorities:

- RCA request and report model
- Elasticsearch-backed RCA query flow
- LangGraph orchestration
- anomaly detection and evidence ranking

Long-term priorities:

- dashboard UI
- feedback loop for RCA quality improvement
- production deployment patterns such as Kubernetes and ingress

## Project Direction

The current repository already demonstrates the critical distributed pipeline:

- authenticated log ingestion
- tenant-aware enrichment
- asynchronous event streaming with Kafka
- persistence in Elasticsearch

The next stage is to build the RCA capability on top of this stable foundation.
