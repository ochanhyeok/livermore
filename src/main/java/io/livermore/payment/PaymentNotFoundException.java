package io.livermore.payment;

public class PaymentNotFoundException extends RuntimeException {
    public PaymentNotFoundException(String id) {
        super("payment not found: " + id);
    }
}
