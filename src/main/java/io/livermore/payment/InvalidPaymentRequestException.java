package io.livermore.payment;

/** Bad client input (HTTP 400) or an unusable receiver quote (HTTP 502, see {@link #upstream}). */
public class InvalidPaymentRequestException extends RuntimeException {

    private final boolean upstream;

    private InvalidPaymentRequestException(String message, boolean upstream) {
        super(message);
        this.upstream = upstream;
    }

    public static InvalidPaymentRequestException client(String message) {
        return new InvalidPaymentRequestException(message, false);
    }

    public static InvalidPaymentRequestException badQuote(String message) {
        return new InvalidPaymentRequestException(message, true);
    }

    public boolean upstream() {
        return upstream;
    }
}
