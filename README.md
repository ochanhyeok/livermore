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

## Architecture

```mermaid
flowchart LR
  subgraph Livermore[Livermore (Spring Boot)]
    R[Receiver agent<br/>agent-card + /a2a/receiver/quote]
    P[Payer agent<br/>PaymentService → PaymentEngine]
    DB[(H2 file DB<br/>Payment + audit trail)]
    W[RecoveryWorker<br/>startup + every 3 s]
  end
  H[Human approver]
  HSP[HSP Agentic Payment<br/>MCP: create_order … query_payment]
  NET[(Payment network<br/>e.g. Sepolia USDC)]
  HSK[(HSK Chain<br/>LivermoreSettlementRegistry)]

  P -- A2A quote --> R
  H -- approve-sign / approve-submit --> P
  P <--> DB
  W --> P
  P -- MCP Streamable HTTP --> HSP
  HSP -- broadcasts EIP-3009 transfer --> NET
  P -- record(paymentRequestId, …) --> HSK
```

## State machine

Every state is committed before the next external call. Bold edges are the only way out of an in-doubt state.

```mermaid
stateDiagram-v2
  [*] --> REQUESTED
  REQUESTED --> ORDER_CREATING
  REQUESTED --> REJECTED: over cap
  ORDER_CREATING --> ORDER_CREATED: create_order
  ORDER_CREATED --> AWAITING_SIGN_APPROVAL: prepare_payment (quote locked)
  AWAITING_SIGN_APPROVAL --> SIGNED: human approves + EIP-712 sign
  SIGNED --> MANDATE_FINALIZED: finalize_payment
  MANDATE_FINALIZED --> AWAITING_SUBMIT_APPROVAL
  AWAITING_SUBMIT_APPROVAL --> SUBMITTING: human approves (fence persisted)
  SUBMITTING --> SUBMITTED: submit_payment / recovery query
  SUBMITTED --> SAFE: payment-safe
  SUBMITTED --> FINALIZED: payment-finalized
  SAFE --> FINALIZED
  FINALIZED --> RECORDING_ONCHAIN
  RECORDING_ONCHAIN --> RECORDED_ONCHAIN: record() / already recorded
  AWAITING_SIGN_APPROVAL --> QUOTE_EXPIRED: 5 min / 30043
  AWAITING_SUBMIT_APPROVAL --> QUOTE_EXPIRED
  SUBMITTING --> QUOTE_EXPIRED: gateway has no payment AND signature expired
  QUOTE_EXPIRED --> AWAITING_SIGN_APPROVAL: re-prepare (new approval + signature)
  SUBMITTED --> FAILED: payment-failed
```

## What happens when it crashes

| Crash point | Persisted state | On restart | Result |
|---|---|---|---|
| During `create_order` | `ORDER_CREATING` | creates the order again | no funds can move without a signature; at worst one unpaid order is orphaned |
| After signing | `SIGNED` | continues with `finalize_payment` | same signature, same quote |
| Just before `submit_payment` | `SUBMITTING` | **query only**. The gateway has no payment, so it waits until the signed `validBefore` + 60 s, then re-quotes | the old authorization can no longer execute, so the payment is made once |
| Right after the gateway accepted `submit_payment` | `SUBMITTING` | **query only**. The gateway has it, so the agent adopts its status | `submit_payment` called exactly once |
| During `record()` on HSK Chain | `RECORDING_ONCHAIN` | `isRecorded()` first | the contract also reverts duplicates |

All of these are covered by tests (`PaymentFlowIntegrationTest`) and by `scripts/demo.sh`, which kills the JVM for real.

## Payer safety

- Explicit human approval before signing **and** before submitting. The approver may pin the `tokenTotalRaw`
  they reviewed; if the agent re-quoted in between, the approval is rejected with 409.
- Per-payment cap on the USD quote, and again on the locked token amount (`max-per-payment-usd + max-gas-usd`).
- `pay_to` and `payer` returned by `prepare_payment` must match the quoted recipient and our wallet.
- The payer's balance of the exact token contract is checked before signing.
- The eip712 object from `prepare_payment` is signed unchanged. JWTs and payloads are never built locally.
- The registry client refuses to start recording when the key is not the registry `operator`.

## Known limitations

- HSP tool argument names and the cart-mandate layout follow the HSP guide. They still need checking
  against the live MCP schemas (`GET /admin/hsp/tools`) once QA allowlisting is done.
- A crash during `create_order` can leave one unpaid orphan order (no funds at risk).
- Single instance. Locks are in-process; the DB `@Version` guards against concurrent writers.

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

**Crash demo:** `scripts/demo.sh` (needs `CHAOS_ENABLED=true`) runs the whole story: A2A quote →
two human approvals → the JVM is halted right after the gateway accepts `submit_payment` → restart
→ recovery by query only → finalized → receipt on HSK Chain. It ends by printing the audit trail and the
duplicate-submission count. Add `--yes` to skip the prompts.

## Demo video

https://youtu.be/2-w2LaA7GPw (2 min). Recorded from the live demo console at `/demo/` with `scripts/video/rec.mjs`: the server is really killed after submit and really restarted. HSP runs on the mock gateway in this video (QA allowlist pending).

## Live HSP payment (2026-12-03)

After the QA allowlist was activated, one real payment ran through HSP QA end to end with both human approvals:

| Step | Result |
|---|---|
| create_order → prepare_payment | 0.11 USD → token_total_raw 110045 (0.110045 USDC, Sepolia, eip3009) |
| submit_payment | called **once**, then only query_payment |
| HSP status | payment-included → payment-safe → **payment-finalized** (~19 min) |
| Sepolia tx | [0x1484eb78…97f8](https://sepolia.etherscan.io/tx/0x1484eb78a5f8c7cb20a1eeb4d5db0c48a112f78cc7bdf283ac370b98bf7997f8) |
| HSK Chain receipt | [0xb954279b…5aef](https://testnet-explorer.hskchain.net/tx/0xb954279bd413347799b922f5ad88fb4275bcdac0fa2da33c4e6504cba7eb5aef) |

Open item: query_payment returns `merchant_name: ""` and `attribution_verified: false` although create_order was called with `merchant_name: "Livermore"`; asked the HSP team.

The live run surfaced four bugs the mock could not: SSE events ending in a blank line were dropped, Sepolia lists two USDC tokens (select by contract address), `amount.value` must be a decimal string, and a definite create_order refusal was retried as "outcome unknown".

## Deployments

| Network | Contract | Address |
|---|---|---|
| HSK Chain Testnet (133) | `LivermoreSettlementRegistry` | [`0x0b1e10EfbB52cb5004023B59DcB3faF16ea1E2d6`](https://testnet-explorer.hskchain.net/address/0x0b1e10EfbB52cb5004023B59DcB3faF16ea1E2d6) |

## Stack

Java 21 · Spring Boot 4 · Spring Data JPA + H2 · web3j (EIP-712, contract calls) · a minimal MCP
Streamable-HTTP client · Solidity 0.8.24.
