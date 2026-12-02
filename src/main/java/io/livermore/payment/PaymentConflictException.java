package io.livermore.payment;

/** The request does not fit the payment's current state (HTTP 409). */
public class PaymentConflictException extends RuntimeException {
    public PaymentConflictException(String message) {
        super(message);
    }
}
