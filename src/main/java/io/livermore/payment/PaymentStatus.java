package io.livermore.payment;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Persisted payment state and the only transitions allowed between states.
 * ORDER_CREATING / SUBMITTING / RECORDING_ONCHAIN are "in doubt" states: a call may have been
 * sent and we do not yet know its outcome.
 */
public enum PaymentStatus {
    REQUESTED,
    ORDER_CREATING,
    ORDER_CREATED,
    AWAITING_SIGN_APPROVAL,     // quote locked by prepare_payment, waiting for a human
    SIGNED,
    MANDATE_FINALIZED,
    AWAITING_SUBMIT_APPROVAL,
    SUBMITTING,                 // submit_payment may have been sent: from here on, query only
    SUBMITTED,
    SAFE,
    FINALIZED,
    RECORDING_ONCHAIN,
    RECORDED_ONCHAIN,
    QUOTE_EXPIRED,              // re-prepare and re-sign; the old signature is discarded
    FAILED,
    REJECTED;                   // payer policy refused (cap, recipient mismatch, ...)

    private static final Map<PaymentStatus, Set<PaymentStatus>> NEXT = new EnumMap<>(PaymentStatus.class);

    static {
        NEXT.put(REQUESTED, EnumSet.of(ORDER_CREATING, REJECTED));
        // FAILED only when the gateway explicitly refused the order (nothing was created).
        NEXT.put(ORDER_CREATING, EnumSet.of(ORDER_CREATING, ORDER_CREATED, FAILED));
        NEXT.put(ORDER_CREATED, EnumSet.of(AWAITING_SIGN_APPROVAL, REJECTED));
        NEXT.put(QUOTE_EXPIRED, EnumSet.of(AWAITING_SIGN_APPROVAL, REJECTED));
        NEXT.put(AWAITING_SIGN_APPROVAL, EnumSet.of(SIGNED, QUOTE_EXPIRED));
        NEXT.put(SIGNED, EnumSet.of(MANDATE_FINALIZED, QUOTE_EXPIRED));
        NEXT.put(MANDATE_FINALIZED, EnumSet.of(AWAITING_SUBMIT_APPROVAL, QUOTE_EXPIRED));
        NEXT.put(AWAITING_SUBMIT_APPROVAL, EnumSet.of(SUBMITTING, QUOTE_EXPIRED));
        // SUBMITTING may only leave to QUOTE_EXPIRED when the gateway provably never executed it.
        NEXT.put(SUBMITTING, EnumSet.of(SUBMITTED, SAFE, FINALIZED, FAILED, QUOTE_EXPIRED));
        NEXT.put(SUBMITTED, EnumSet.of(SAFE, FINALIZED, FAILED));
        NEXT.put(SAFE, EnumSet.of(FINALIZED, FAILED));
        NEXT.put(FINALIZED, EnumSet.of(RECORDING_ONCHAIN));
        NEXT.put(RECORDING_ONCHAIN, EnumSet.of(RECORDED_ONCHAIN));
        NEXT.put(RECORDED_ONCHAIN, EnumSet.noneOf(PaymentStatus.class));
        NEXT.put(FAILED, EnumSet.noneOf(PaymentStatus.class));
        NEXT.put(REJECTED, EnumSet.noneOf(PaymentStatus.class));
    }

    /** States the background worker drives without a human. */
    public static final Set<PaymentStatus> AUTOMATIC = EnumSet.of(
            REQUESTED, ORDER_CREATING, ORDER_CREATED, QUOTE_EXPIRED, SIGNED, MANDATE_FINALIZED,
            SUBMITTING, SUBMITTED, SAFE, FINALIZED, RECORDING_ONCHAIN);

    /** From SUBMITTING on, submit_payment is never called again for this payment. */
    public static final Set<PaymentStatus> SUBMIT_FENCED = EnumSet.of(
            SUBMITTING, SUBMITTED, SAFE, FINALIZED, RECORDING_ONCHAIN, RECORDED_ONCHAIN);

    public boolean canMoveTo(PaymentStatus to) {
        return NEXT.get(this).contains(to);
    }

    public boolean terminal() {
        return NEXT.get(this).isEmpty();
    }

    public boolean submitFenced() {
        return SUBMIT_FENCED.contains(this);
    }
}
