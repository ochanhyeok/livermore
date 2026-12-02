// SPDX-License-Identifier: MIT
pragma solidity ^0.8.24;

/// @title LivermoreSettlementRegistry
/// @notice On-chain receipt registry for HSP agent payments.
///         One paymentRequestId can be recorded exactly once (on-chain idempotency).
contract LivermoreSettlementRegistry {
    struct Receipt {
        address payer;
        address payTo;
        uint256 amountRaw;   // token_total_raw from HSP (raw units)
        bytes32 hspTxHash;   // payment.tx_signature from query_payment
        uint64 recordedAt;
    }

    address public immutable operator;
    mapping(bytes32 => Receipt) private receipts;
    uint256 public totalRecorded;

    event SettlementRecorded(
        bytes32 indexed paymentKey,
        address indexed payer,
        address indexed payTo,
        uint256 amountRaw,
        bytes32 hspTxHash,
        string paymentRequestId,
        string network
    );

    error NotOperator();
    error AlreadyRecorded(bytes32 paymentKey);
    error InvalidReceipt();

    constructor() {
        operator = msg.sender;
    }

    modifier onlyOperator() {
        if (msg.sender != operator) revert NotOperator();
        _;
    }

    function keyOf(string calldata paymentRequestId) public pure returns (bytes32) {
        return keccak256(bytes(paymentRequestId));
    }

    /// @dev Reverts with AlreadyRecorded if the same paymentRequestId was recorded before.
    function record(
        string calldata paymentRequestId,
        address payer,
        address payTo,
        uint256 amountRaw,
        bytes32 hspTxHash,
        string calldata network
    ) external onlyOperator returns (bytes32 paymentKey) {
        if (bytes(paymentRequestId).length == 0 || payer == address(0) || payTo == address(0) || amountRaw == 0) {
            revert InvalidReceipt();
        }
        paymentKey = keyOf(paymentRequestId);
        if (receipts[paymentKey].recordedAt != 0) revert AlreadyRecorded(paymentKey);

        receipts[paymentKey] = Receipt(payer, payTo, amountRaw, hspTxHash, uint64(block.timestamp));
        unchecked { totalRecorded++; }

        emit SettlementRecorded(paymentKey, payer, payTo, amountRaw, hspTxHash, paymentRequestId, network);
    }

    function isRecorded(string calldata paymentRequestId) external view returns (bool) {
        return receipts[keyOf(paymentRequestId)].recordedAt != 0;
    }

    function getReceipt(string calldata paymentRequestId) external view returns (Receipt memory) {
        return receipts[keyOf(paymentRequestId)];
    }
}
