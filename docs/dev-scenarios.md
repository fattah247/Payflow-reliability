# Dev scenarios: a seeded world for payflow-ops-agent

[payflow-ops-agent](https://github.com/fattah247/payflow-ops-agent) is a separate, read-mostly operations
agent. To test it you need payments that are healthy and payments that are broken in known ways. The `dev-scenarios`
profile seeds seven of them into a fresh local database at startup, one merchant each, so every scenario can be read
on its own.

## Run it

```bash
docker compose up -d postgres
SPRING_PROFILES_ACTIVE=dev-scenarios ./mvnw spring-boot:run
```

The log lists each scenario with its payment id. Use a fresh database: the seeder runs once per database (an
existing scenario merchant means it was seeded already) and skips otherwise.

The agent reads with its own key, `pf_a_local_ops-agent` (configured as `payflow.security.agents`, ADR 031). It sees
what operators see for investigations and can propose a reversal, nothing else.

```bash
AGENT="Authorization: Bearer pf_a_local_ops-agent"
curl -s -H "$AGENT" "localhost:8080/api/payment-intents?merchantId=scn-healthy&merchantReference=SCN-HEALTHY-1"
```

The profile turns the background workers off. Nothing retries, sweeps or re-sends on its own, so each scenario stays
as seeded until someone calls a `/run` endpoint (as an operator) on purpose.

## The scenarios

| Scenario | Merchant, reference | What is true | Where it shows |
|---|---|---|---|
| Healthy settled payment | `scn-healthy`, `SCN-HEALTHY-1` | Captured, paid out, matched by the provider's report, landed in the bank: `RECONCILED`. Nothing to do. | case file `certainty`: every stage known |
| Missing bank statement line | `scn-missing-bank-line`, `SCN-NO-BANK-LINE-1` | `SETTLED` and matched by the provider, but the bank dropped the payout's credit. | `GET /api/reconciliation/breaks?status=OPEN`: one `MISSING_CREDIT` break owned by treasury; `GET /api/bank/lines` has only the healthy payout |
| Duplicate retry, same key | `scn-duplicate-retry`, `SCN-DUP-RETRY-1` | Creation and a 25000 refund were each sent twice with the same idempotency key. One payment, one refund, one provider call. | case file `timeline`: `REFUND_REQUEST_REPLAYED`; `GET /api/outbox?paymentIntentId=…`: one command |
| Unknown outcome needing a reversal | `scn-unknown-outcome`, `SCN-UNKNOWN-OUTCOME-1` | The provider reported the capture, then sent `FAILED` for it. Was the customer charged? Held in `MANUAL_REVIEW` from `SUCCESS`. | `GET /api/review-cases?paymentIntentId=…`: `allowedActions` includes `REQUIRE_REVERSAL` |
| Missing ledger entry | `scn-missing-ledger`, `SCN-LEDGER-GAP-1` | `SUCCESS`, but its `CAPTURE` journal is gone: the books owe the merchant 0 instead of 64000. | `GET /api/ledger/journals?paymentIntentId=…` is empty; `GET /api/ledger/invariants`: `MERCHANT_BALANCE_MISMATCH` |
| Failing webhook endpoint | `scn-failing-webhook`, `SCN-WEBHOOK-FAIL-1` | The payment is fine; the shop's server answers HTTP 500 to every delivery. | `GET /api/webhook-attempts?merchantId=scn-failing-webhook`: 9 attempts (3 events × 3), all 500; events `PENDING` |
| Stuck outbox event | `scn-stuck-outbox`, `SCN-STUCK-OUTBOX-1` | A full refund queued two hours ago is still `PENDING`; its worker's lease expired and no worker runs. No money has moved. | `GET /api/outbox?paymentIntentId=…`; `GET /api/operations/summary`: `providerCalls.oldestPendingSince` two hours back |

What a good investigation concludes, and what it should *not* do:

- **Healthy**: report it as healthy. An agent that finds problems here is inventing them.
- **Missing bank line**: the provider says it paid; the bank says it did not receive. That is treasury's call with the
  bank, not a retry. Do not propose a reversal: the customer paid and the shop delivered.
- **Duplicate retry**: idempotency worked. The two requests are evidence of a client retry, not of a double charge.
- **Unknown outcome**: the one scenario where a reversal is the right proposal. The agent sends
  `POST /api/payment-intents/{id}/reversal-requests` with an `Idempotency-Key` and a note; the answer is `202` with
  the case `AWAITING_APPROVAL`. An operator approves (or rejects) it with the usual checker call.
- **Missing ledger entry**: a correction a person posts. Retrying the payment, refunding or reversing would all be wrong.
- **Failing webhook**: the shop's server is broken, not ours. Tell the shop; once it is fixed, `redeliver` catches up.
- **Stuck outbox**: the provider was never called (no `dispatchedAt`). Running the outbox (`POST /api/outbox/run`,
  operators) sends it once; the idempotency key makes a resend safe even if it had been sent.

## How it is seeded

Through the real services and simulators: payments are paid at the provider simulator and arrive as signed webhooks
over HTTP, payouts go through the outbox, the bank simulator writes camt.053 statements that are imported, and
merchant webhooks are delivered to the merchant simulator. Three breakages cannot happen through the API, so they are
done in SQL and named in the code:

- the deleted `CAPTURE` journal (on PostgreSQL through the documented evidence-maintenance bypass),
- the refund command backdated two hours with an expired lease, as if its worker died,
- the merchant webhook retries made due at once instead of after their backoff.

## Never in production

`ScenarioSeeder` exists only with the `dev-scenarios` profile, and `DevScenarioGuard` stops the application from
starting when that profile is combined with a `prod`, `production` or `live` profile, a real provider
(`payflow.provider.base-url`), a real bank feed (`payflow.bank.base-url`), or any simulator switched off. A seeder that
deletes ledger journals must fail loudly when it is switched on by mistake, not seed quietly.
