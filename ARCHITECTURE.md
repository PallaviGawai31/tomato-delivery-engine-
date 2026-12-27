# Architecture

```
React UI / Clients
       │
       ▼
Spring REST API (Api.java) ──► SSE Tracking (/api/orders/:id/track)
       │
       ▼
Core State & Geo Grid (Core.java, synchronized)
       ▲
       │
@Scheduled Dispatch Worker (200ms)
```

## Data Model
- **User**: `id`, `email`, `passwordHash`, `role` (`CUSTOMER | RESTAURANT | RIDER | ADMIN`), `capacity` (default 2).
- **Order**: `id`, `customerId`, `restaurantId`, `riderId`, `status` (`PLACED | ACCEPTED | READY | PICKED_UP | DELIVERED | CANCELLED`), `total`, `paid`, `drop {lat, lng}`, `createdAt`.
- **Offer**: `offerId`, `orderId`, `riderId`, `expiresAt` (30s TTL).
- **RiderLocation**: `riderId`, `lat`, `lng`, `updatedAt` (marked offline after 60s without ping).

## Concurrency & Double-Assignment Prevention
- All state transitions, offer creation, and offer acceptance synchronize on `Core`.
- When an order is `READY`, the dispatch worker finds the nearest online rider with available capacity and creates an `Offer` that reserves 1 capacity slot.
- If a rider accepts after the 30s timeout or after another rider won, the acceptance is rejected.

## Trade-offs & Scaling Path
- **Current**: Single JVM instance with in-memory `ConcurrentHashMap` / synchronized `Core` — fast, zero external dependencies, data resets on restart.
- **Next**: PostgreSQL with `SELECT ... FOR UPDATE` row locks, Redis `GEOADD` / `GEORADIUS` for rider locations, and Kafka/RabbitMQ for durable dispatch queues.
