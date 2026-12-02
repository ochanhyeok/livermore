package io.livermore.payment;

import java.util.EnumSet;
import java.util.Set;

/**
 * Persisted payment state. Every state is saved before the next external call.
 * ORDER_CREATING / SUBMITTING / RECORDING_ONCHAIN are "in doubt" states: the call was (maybe)
 * sent and we do not yet know the outcome.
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

    /** States the background worker drives without a human. */
    public static final Set<PaymentStatus> AUTOMATIC = EnumSet.of(
            REQUESTED, ORDER_CREATING, ORDER_CREATED, QUOTE_EXPIRED, SIGNED, MANDATE_FINALIZED,
            SUBMITTING, SUBMITTED, SAFE, FINALIZED, RECORDING_ONCHAIN);

    /** From SUBMITTING on, submit_payment is never called again for this payment. */
    public static final Set<PaymentStatus> SUBMIT_FENCED = EnumSet.of(
            SUBMITTING, SUBMITTED, SAFE, FINALIZED, RECORDING_ONCHAIN, RECORDED_ONCHAIN);

    public boolean terminal() {
        return this == RECORDED_ONCHAIN || this == FAILED || this == REJECTED;
    }
}
