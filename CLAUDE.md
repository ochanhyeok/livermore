# Livermore — HSK Chain Horizon Hackathon Seoul (Track 2: Agent Payments & A2A Settlement)

## Deadline
- Registration/submission closes **2026-12-03 13:00 KST** on DoraHacks (dorahacks.io/hackathon/hskchainseoul). Late = rejected.
- Submit: Git repo link, 2–3 min demo video, contract address, description. Goal: submit tonight.
- Demo teams announced 12/4; Demo Day 12/5 Seoul. Demo/winning teams must deploy contracts to HSK Chain **mainnet** (chain 177). Testnet is fine for the submission.
- Entries must be original and built during the hackathon. Do not copy other teams' repos.

## Team / identity (must be identical everywhere)
- Team name = `merchant_name` = **Livermore** (exact case). Used for HSP attribution; also registered in the QA IP allowlist sheet.
- Dev machine public egress IP: <dev egress IP — see QA allowlist sheet> (allowlist requested; wait for ✅ in sheet). If IP changes, update the sheet. Keep VPN off.

## Concept: exactly-once agent payments
"Livermore went bankrupt several times. Our agent pays exactly once."
- Receiver Agent: quotes payment terms for a task (price, pay_to).
- Payer Agent: checks terms against policy (per-payment cap), pays through HSP.
- Differentiator: financial-grade consistency — idempotency, persisted state machine, crash recovery, quote-expiry re-signing, never double-submit.
- On-chain: `LivermoreSettlementRegistry` on HashKey Chain testnet (133) records a receipt per paymentRequestId; a duplicate reverts (on-chain idempotency).

## Stack
Java 21, Spring Boot 3, Spring Data JPA (H2 file DB so state survives restarts), web3j (EIP-712 signing + contract calls), MCP Java client (Streamable HTTP). Fallback if MCP client is a problem: call JSON-RPC directly over HTTP POST with RestClient (`initialize` → keep `Mcp-Session-Id` header → `tools/call`). Give up on the SDK after 30 min.

## HSP Agentic Payment (QA) — facts from the official guide
- MCP endpoint: `https://mcp-qa.hashkeymerchant.com/` (Streamable HTTP). Health: `GET /health` → `{"status":"ok"}`.
- Config key: `hsp-agentic-payment`. Claude Code: `claude mcp add --transport http hsp-agentic-payment https://mcp-qa.hashkeymerchant.com/ --scope user`
- No App Key/Secret needed (HSP manages them server-side). Only IP allowlisting. Do not retry a blocked endpoint repeatedly.
- 8 tools must all exist: get_chain_config, create_order, get_order, prepare_payment, finalize_payment, estimate_fee, submit_payment, query_payment. **Read live input schemas before calling. Never invent arguments.**
- Flow:
  1. `get_chain_config` → use its network, chain_id, token address, decimals, payment_protocol. Do not hardcode from memory.
  2. `create_order(merchant_name, pay_to, cart_mandate)` — amount.currency USD; no merchant_authorization; method_data.supported_methods = `https://www.x402.org/`, data.x402Version = 2. Returns flow_id, payment_request_id, payment_url. Keep both IDs.
  3. `prepare_payment(flow_id, payer, protocol)` → eip712, cart_hash, token_total_raw, quote_expires_at, payment_payload, payment_mandate_contents.
  4. Show pay_to / payer / token_total_raw, get explicit user approval, then sign the returned eip712 unchanged (65-byte 0x signature).
  5. `finalize_payment(signature, payment_payload, payment_mandate_contents, cart_hash)` (pass returned values unchanged, types per schema) → payment_mandate_json. Never build the JWT yourself.
  6. Show again, get approval, then `submit_payment(payment_mandate_json unchanged)` → status payment-submitted (not final).
  7. `query_payment(flow_id or payment_request_id, expected_merchant_name="Livermore")` every 15 s. attribution_verified must be true.
- Statuses: submitted/verified/processing/included/timeout → keep polling the same payment (timeout is recoverable; never create a new order). payment-safe → on-chain, half confirmations, NOT final. payment-finalized → final. payment-failed → report status_reason. tx hash in payment.tx_signature.
- Quote valid 5 min. On expiry or Gateway error 30043 → prepare_payment again and re-sign. Never submit an old signature.
- If a submit response is uncertain → query first. Never blindly resubmit or create a duplicate order.
- Payer must hold the exact token contract. USDC = EIP-3009 (no Permit2 approval needed). Gas: check gas_fee_advanced; Gateway broadcasts.

## Wallet / tokens
- Test-only MetaMask account (Google login). Holds 20 Sepolia USDC (Circle faucet) and 1 testnet HSK (faucet.hsk.xyz). Payment network: Sepolia (11155111), USDC `0x1c7D4B196Cb0C7B01d743Fbc6116a902379C7238` — confirm with get_chain_config.
- Same wallet deploys the registry (becomes `operator`) and is used by the backend.
- Private key only in `.env` (gitignored). Never commit, never log.

## Contract
`contracts/LivermoreSettlementRegistry.sol` (compiles with solc 0.8.24). `record(paymentRequestId, payer, payTo, amountRaw, hspTxHash, network)` onlyOperator, reverts `AlreadyRecorded` on duplicate. Deploy via Remix + MetaMask on HashKey testnet: RPC `https://testnet.hsk.xyz`, chain 133, explorer `https://testnet-explorer.hskchain.net`. Mainnet later: RPC `https://mainnet.hsk.xyz`, chain 177.

## Payment state machine (persist every transition BEFORE the next external call)
REQUESTED → ORDER_CREATED → PREPARED → AWAITING_SIGN_APPROVAL → SIGNED → MANDATE_FINALIZED → AWAITING_SUBMIT_APPROVAL → SUBMITTED → SAFE → FINALIZED → RECORDED_ONCHAIN
Side exits: QUOTE_EXPIRED (→ back to PREPARED), FAILED.
- Idempotency-Key header on POST /payments → same key returns the same payment, never a second order.
- Recovery scheduler on startup + periodic: anything SUBMITTED or later → only query_payment, never resubmit. Before SUBMITTED → resume from the persisted step (re-prepare if quote expired).
- Approvals: POST /payments/{id}/approve-sign and /approve-submit (human in the loop, required by the HSP guide). Optional auto-approve under a per-payment cap for the demo, clearly labeled.

## Architecture
- `HspGateway` interface → `McpHspGateway` (real) and `MockHspGateway` (same shapes, moves nothing, never fakes a tx hash). Mode via `HSP_MODE=mcp|mock`.
- Receiver agent endpoints: `GET /.well-known/agent-card.json`, `POST /a2a/receiver/quote`.
- Payer agent: `POST /payments` (Idempotency-Key), approvals, `GET /payments/{id}`.

## Plan for tonight
1. Remix deploy registry (save address).
2. Spring core: gateway interface + mock, entity/state machine, full flow.
3. Idempotency, recovery scheduler, quote re-sign, approvals, on-chain record via web3j.
4. Live HSP test once allowlist ✅ (else mock end-to-end and note it).
5. README (architecture, state machine, crash-recovery scenario) + demo video: normal payment → kill server mid-payment → restart → recovered, zero duplicates → receipt on explorer. Submit on DoraHacks.
6. If time: Spring AI LLM step ("is this quote reasonable? pay or not") so the track's "AI agent" angle is stronger.
