# fixforward-quotation-service
Quotation management microservice for FixForward, responsible for provider quotations, itemised quotation items, labour and parts charges, quotation status, quotation comparison and customer acceptance.

## Quick start

```powershell
mvn -B clean verify
if (-not (Test-Path .env)) { Copy-Item .env.example .env }
# Edit .env: set the shared JWT_SECRET and dedicated Quotation OAuth2 client credentials.
docker compose up --build --detach
Invoke-RestMethod http://localhost:8085/actuator/health
```

See [docs/DEVELOPER_GUIDE.md](docs/DEVELOPER_GUIDE.md) for the API workflow, Postman steps, database migration details, Docker commands, CI checks and pull request workflow.


## K5 ownership and authorization

Quotation submission resolves the Provider Service profile UUID using the original authenticated provider JWT at \`GET /api/providers/me\`. It does not confuse Identity \`userId\` with the provider-profile ID. The request body must not contain \`providerId\` or \`customerId\`. Before persistence, Quotation Service verifies that the repair request is \`READY_FOR_MATCHING\`, obtains the customer owner from the Repair Request Service snapshot, and confirms that the provider profile is in Matching Service's persisted candidate set. Internal reads use a dedicated Identity OAuth2 client-credentials identity and \`matching.read\`; the service fails closed if an upstream check is unavailable.

Customer quotation list/detail/analysis/acceptance operations are scoped to the authenticated customer \`userId\`. Provider detail/cancellation operations are scoped to the authoritative Provider Service profile UUID. See [K5 Ownership Contract](docs/K5_OWNERSHIP_CONTRACT.md) for exact endpoints, roles, and error behavior.

Copy \`.env.example\` to \`.env\` for local Docker Compose. Configure the same Base64 \`JWT_SECRET\` used by Identity/K4 for HS256 customer/provider tokens. Configure the dedicated \`QUOTATION_OAUTH2_CLIENT_ID\` and \`QUOTATION_OAUTH2_CLIENT_SECRET\` registered by Identity Service with \`matching.read\`; do not reuse Matching Service credentials. Set Identity JWKS/token URLs and the Repair Request, Matching and Provider service URLs for the local network.


## K5.13 — integrate accepted quotation with Booking/Job

When a customer accepts a submitted quotation, Quotation Service commits the quotation status change and a `QuotationAccepted.v1` outbox record in the same database transaction. The event is published to the durable `fixforward.events` topic exchange with routing key `quotation.accepted.v1`. The outbox relay uses persistent messages, correlated publisher confirms and mandatory routing. Failed or unroutable events remain pending for retry.

The event envelope contains `eventId`, `eventType`, `schemaVersion`, `occurredAt`, `quotationId` and `repairRequestId`. Customer and provider identifiers are intentionally not trusted from the message.

Booking Service obtains an Identity Service client-credentials token using the dedicated `BOOKING_OAUTH2_CLIENT_ID` / `BOOKING_OAUTH2_CLIENT_SECRET` identity and the narrow `quotation.accepted.read` scope. It then calls:

`GET /api/v1/internal/quotations/{quotationId}/accepted-snapshot`

The endpoint is protected by the RS256 machine-token validator, issuer/audience checks and the `SCOPE_quotation.accepted.read` authority. It returns canonical customer, provider, repair request and quotation identifiers only while the quotation is `ACCEPTED`.

Only one quotation may be accepted for a repair request. A second acceptance attempt returns HTTP `409 Conflict`; it cannot replace an already accepted quotation after a booking event may have been emitted. The Booking Service consumes the event idempotently and creates the Booking, RepairJob and initial status-history record in one transaction.

See the [K5.13 Booking integration contract](docs/K5.13-BOOKING-INTEGRATION.md) for the event schema, authoritative snapshot, reliability, and required service credentials.
