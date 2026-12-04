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
Java 21, Spring Boot 4.2 (Initializr no longer offers 3.x), Spring Data JPA (H2 file DB `./data/` so state survives restarts), web3j 4.14 (EIP-712 signing + contract calls). MCP: own minimal JSON-RPC client over Streamable HTTP (`hsp/McpClient`: initialize → keep `Mcp-Session-Id` → tools/call, JSON or SSE). No MCP SDK.
- Spring MVC uses Jackson 3 (`tools.jackson`); HSP payloads use Jackson 2 (`com.fasterxml`, via web3j) through `config/Json`. Controllers return records/Maps, never Jackson 2 nodes.
- Run: `cp .env.example .env` → `./gradlew bootRun` (default HSP_MODE=mock). Tests: `./gradlew test`.

## HSP Agentic Payment (QA) — facts from the official guide
- MCP endpoint: `https://mcp-qa.hashkeymerchant.com/` (Streamable HTTP). Health: `GET /health` → `{"status":"ok"}`.
- Config key: `hsp-agentic-payment`. Claude Code: `claude mcp add --transport http hsp-agentic-payment https://mcp-qa.hashkeymerchant.com/ --scope user`
- No App Key/Secret needed (HSP manages them server-side). Only IP allowlisting. Do not retry a blocked endpoint repeatedly.
- 8 tools must all exist: get_chain_config, create_order, get_order, prepare_payment, finalize_payment, estimate_fee, submit_payment, query_payment. **Read live input schemas before calling. Never invent arguments.**
- Extra rules from the guide (rev 2026-10-30): protocol is `tokens[].payment_protocol` = eip3009 or permit2 (permit2 needs a manual Permit2 approval by the team). Check payer balance ≥ token_total_raw before signing. `gas_fee_advanced` true = platform pays gas; false = gas included in total. No terminal status after 10 min → report "Pending confirmation", keep querying. Unknown status/error → show it, never infer. Result fields: payment.tx_signature, payment.network, payment.to_pay_address, payment.payer_address.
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
- **Deployed (HSK testnet 133):** `0x0b1e10EfbB52cb5004023B59DcB3faF16ea1E2d6` — tx `0x72141f23b7470ab0598d87fa690e8f233988c41c05b0b6db9ee56f3ae96b4cca`, operator = payer wallet `0x1d9bA765A2Ec8caE404201B3C2Bc1E995c7A3174`. Compiled solc 0.8.34, EVM paris, optimizer 200 (Remix). Mainnet (177): not yet.
- Verified 2026-12-02: first receipt tx `0xbe5574bc6a224e05fe7043ebc66414006aaabcb00fa8b3e6f8c9d1b892405a4a` (mock HSP payment, network `mock:ethereum-sepolia`); duplicate record() reverts AlreadyRecorded (0x05a64c20); non-operator reverts NotOperator (0x7c214f04).
- Receiver pay_to (generated locally, key only in .env as RECEIVER_PRIVATE_KEY): `0x3f222F6473375f398a47F65f175FDAbd59D9ab58`.
- `scripts/demo.sh [--yes]` = full demo (needs CHAOS_ENABLED=true). Works end-to-end in mock mode with the real key (real Sepolia balance check + real HSK receipt).
`contracts/LivermoreSettlementRegistry.sol` (compiles with solc 0.8.24). `record(paymentRequestId, payer, payTo, amountRaw, hspTxHash, network)` onlyOperator, reverts `AlreadyRecorded` on duplicate. Deploy via Remix + MetaMask on HashKey testnet: RPC `https://testnet.hsk.xyz`, chain 133, explorer `https://testnet-explorer.hskchain.net`. Mainnet later: RPC `https://mainnet.hsk.xyz`, chain 177.

## Payment state machine (persist every transition BEFORE the next external call)
REQUESTED → ORDER_CREATING → ORDER_CREATED → AWAITING_SIGN_APPROVAL → SIGNED → MANDATE_FINALIZED → AWAITING_SUBMIT_APPROVAL → SUBMITTING → SUBMITTED → SAFE → FINALIZED → RECORDING_ONCHAIN → RECORDED_ONCHAIN
Side exits: QUOTE_EXPIRED (→ re-prepare, new approvals + signature), FAILED, REJECTED (payer policy).
- Allowed transitions live in `PaymentStatus` (table); `Payment` aggregate enforces invariants; `PaymentJournal` persists + writes the audit trail; `PaymentEngine` only orchestrates calls.
- SUBMITTING is the fence: after it, only query_payment. If the gateway explicitly has no payment, wait until the signed validBefore/quote expiry + 60 s, then re-quote (the old authorization can no longer execute).
- ORDER_CREATING retry may orphan an unpaid order (no funds can move without a signature) — documented limitation.
- Registry `AlreadyRecorded`: check `isRecorded()` first; treat as success.
- Idempotency-Key header on POST /payments → same key returns the same payment, never a second order.
- Recovery scheduler on startup + periodic: anything SUBMITTED or later → only query_payment, never resubmit. Before SUBMITTED → resume from the persisted step (re-prepare if quote expired).
- Approvals: POST /payments/{id}/approve-sign and /approve-submit with body {"tokenTotalRaw": "..."} (stale amount → 409). Human in the loop is required by the HSP guide; AUTO_APPROVE exists but stays false.
- Demo crash: CHAOS_ENABLED=true + header `X-Chaos-Crash-At: AFTER_SUBMIT|BEFORE_SUBMIT|AFTER_SIGN` → Runtime.halt (like kill -9). `/admin/stats` shows submit_payment_calls and duplicates.

## Architecture
- `HspGateway` interface → `McpHspGateway` (real) and `MockHspGateway` (same shapes, moves nothing, never fakes a tx hash). Mode via `HSP_MODE=mcp|mock`.
- Receiver agent endpoints: `GET /.well-known/agent-card.json`, `POST /a2a/receiver/quote`.
- Admin: `GET /admin/hsp/tools` (live MCP schemas — verify argument names before the first real payment), `/admin/hsp/chain-config`, `/admin/stats`.
- Allowlist active 2026-12-03 (~19:20 KST). Live schemas verified; fixes found only against the real server:
  - SSE responses end with a blank line; `String.split` dropped it → "empty SSE response" (fixed: split limit -1).
  - `get_chain_config` = `{networks:[{chain_id,name}], tokens:[{address,chain_id,symbol,decimals,payment_protocol}]}`; network name is `sepolia`. Sepolia has two eip3009 USDC (`USDC` 0x1c7D… and `USDC1` 0x56dc…) → select by `HSP_TOKEN_ADDRESS` (default 0x1c7D…).
  - `cart_mandate` amount.value must be a decimal **string** ("0.11"); a JSON number → 400 code 10001.
  - `submit_payment.payment_mandate_json` is a string.
  - A definite create_order refusal now → FAILED (was retried every tick as "outcome unknown").
- **First live payment 2026-12-03:** payment_request_id `4fb74ed1-684b-4f5c-af83-1557d932417d`, flow_id `39edf119-f395-4beb-8075-92203996cf93`, 110045 raw USDC, submit once, payment-finalized. Sepolia tx `0x1484eb78a5f8c7cb20a1eeb4d5db0c48a112f78cc7bdf283ac370b98bf7997f8`; HSK receipt tx `0xb954279bd413347799b922f5ad88fb4275bcdac0fa2da33c4e6504cba7eb5aef`. attribution_verified=false (gateway returns merchant_name "") — asked organizers; do not "fix" by guessing.
- Payer agent: `POST /payments` (Idempotency-Key), approvals, `GET /payments/{id}`.

## Plan for tonight
1. Remix deploy registry (save address).
2. Spring core: gateway interface + mock, entity/state machine, full flow.
3. Idempotency, recovery scheduler, quote re-sign, approvals, on-chain record via web3j.
4. Live HSP test once allowlist ✅ (else mock end-to-end and note it).
5. README (architecture, state machine, crash-recovery scenario) + demo video: normal payment → kill server mid-payment → restart → recovered, zero duplicates → receipt on explorer. Submit on DoraHacks.
6. If time: Spring AI LLM step ("is this quote reasonable? pay or not") so the track's "AI agent" angle is stronger.
