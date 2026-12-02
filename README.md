# Livermore — exactly-once agent payments on HSP

> Jesse Livermore went bankrupt several times. Our agent pays exactly once.

Built for **HSK Chain Horizon Hackathon Seoul — Track 2: Agent Payments & A2A Settlement**.

A **receiver agent** quotes payment terms for a task. A **payer agent** checks the terms against its
policy and pays through **HSP Agentic Payment** (create_order → prepare_payment → EIP-712 signature →
finalize_payment → submit_payment → query_payment). It then records a receipt in
`LivermoreSettlementRegistry` on **HSK Chain**, where a duplicate `paymentRequestId` reverts.

What sets it apart is financial-grade consistency:

- **Persisted state machine.** Every state is committed *before* the next external call (H2 file DB).
- **Submit fence.** Once `SUBMITTING` is persisted, `submit_payment` is never called again. Recovery only queries.
- **Crash recovery.** On restart every in-flight payment resumes from its persisted state. If a submit
  was in doubt and the gateway has no record of it, the agent waits until the signed authorization
  can no longer execute before it re-quotes.
- **Idempotency-Key.** The same key returns the same payment. The same key with a different body gets 409.
- **Quote expiry / Gateway 30043.** The agent re-prepares and requires fresh human approval and a fresh
  signature. An old signature is never submitted.
- **Human in the loop.** Explicit approval is required before signing and before submitting, as the HSP guide requires.
- **On-chain idempotency.** The registry rejects a second receipt for the same payment.

## Run

```bash
cp .env.example .env        # HSP_MODE=mock by default (offline, moves no funds)
./gradlew bootRun
./gradlew test              # unit + integration tests, including injected-crash scenarios
```

```bash
# A2A: discover the receiver agent and pay for a task
curl localhost:8080/.well-known/agent-card.json
curl -X POST localhost:8080/payments -H 'Idempotency-Key: demo-1' -H 'Content-Type: application/json' \
     -d '{"task":"translate a paragraph"}'
curl -X POST localhost:8080/payments/{id}/approve-sign   -H 'Content-Type: application/json' -d '{"tokenTotalRaw":"..."}'
curl -X POST localhost:8080/payments/{id}/approve-submit -H 'Content-Type: application/json' -d '{"tokenTotalRaw":"..."}'
curl localhost:8080/payments/{id}     # status + full audit trail
curl localhost:8080/admin/stats       # submit_payment calls / duplicates
```

Crash demo: start with `CHAOS_ENABLED=true` and add the header `X-Chaos-Crash-At: AFTER_SUBMIT`. The JVM
halts right after the gateway accepts the submission. Restart the app and the payment recovers by
query only, with no second submission.

## Deployments

| Network | Contract | Address |
|---|---|---|
| HSK Chain Testnet (133) | `LivermoreSettlementRegistry` | [`0x0b1e10EfbB52cb5004023B59DcB3faF16ea1E2d6`](https://testnet-explorer.hskchain.net/address/0x0b1e10EfbB52cb5004023B59DcB3faF16ea1E2d6) |

## Stack

Java 21 · Spring Boot 4 · Spring Data JPA + H2 · web3j (EIP-712, contract calls) · a minimal MCP
Streamable-HTTP client · Solidity 0.8.24.

_More documentation (architecture, state diagram, deployed addresses, demo video) coming._
