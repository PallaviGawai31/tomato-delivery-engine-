# Tomato Live (Spring Boot + React)

Order dispatch and live tracking backend for a high-throughput food delivery platform.

## Setup (Java 17+, Maven, Node 20+ optional)

```bash
# 1. Start the server (EVAL_MODE=true enables /api/eval/actors)
EVAL_MODE=true WEBHOOK_SECRET=whsec_aiopen_r2_test mvn spring-boot:run
```

In Windows PowerShell:
```powershell
$env:EVAL_MODE="true"
$env:WEBHOOK_SECRET="whsec_aiopen_r2_test"
mvn spring-boot:run
```

- **UI**: `http://localhost:3000/`
- **OpenAPI / Swagger Docs**: `http://localhost:3000/docs`
- **Environment variables**: see `.env.example`

## Tests & Simulator

```bash
mvn test          # JUnit 5 integration tests (idempotency, state machine, webhook HMAC)
npm test          # Race test (test.js): 30 orders, 10 riders, capacity 2
npm run simulate  # G2 simulator (simulate.js): 100 moving riders, 200 orders
```

## Test logins

Create accounts via `POST /api/auth/register` with `role` in `CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`, or seed actors via `POST /api/eval/actors` when `EVAL_MODE=true`.

## Feature status

- **M1 (Auth & Roles)**: JWT auth (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`), validation, consistent `ApiError` JSON, `/docs` OpenAPI.
- **M2 (Order State Machine)**: `PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED` (+ cancellation rules), `Idempotency-Key` order creation.
- **M3 (Rider Locations)**: High-frequency location pings, spatial grid lookup, 60s inactivity -> offline.
- **M4 (Async Dispatch)**: `@Scheduled` 200ms dispatch worker, 30s offer timeout, synchronized lock + capacity reservation prevents double assignment.
- **M5 (Live Tracking)**: `GET /api/orders/:id/track` (SSE) with live rider location and ETA updates.
- **M6 (Payments)**: `POST /api/payments/webhook` with `X-Signature: t=...,v1=...` HMAC-SHA256 verification and idempotent processing.
- **M7 (AI Support)**: `POST /api/support/ask` grounded in live order data (rule-based).

## AI usage log

- Initial Spring Boot + React scaffold generated with AI assistance.
- Fixed `pom.xml` (`commons-logging` version), added `package.json` for ESM test execution, added JUnit 5 integration tests (`TomatoIntegrationTest.java`), and added the 200-order / 100-rider simulator (`simulate.js`).
