package io.livermore.payment;

/** HSP query_payment status -> our state. Unknown statuses map to null (shown, never guessed). */
final class HspStatuses {

    private HspStatuses() {}

    static PaymentStatus map(String hspStatus) {
        if (hspStatus == null) {
            return null;
        }
        return switch (hspStatus) {
            // payment-timeout is recoverable: keep querying the same payment
            case "payment-submitted", "payment-verified", "payment-processing", "payment-included", "payment-timeout" ->
                    PaymentStatus.SUBMITTED;
            case "payment-safe" -> PaymentStatus.SAFE;
            case "payment-finalized" -> PaymentStatus.FINALIZED;
            case "payment-failed" -> PaymentStatus.FAILED;
            default -> null;
        };
    }
}
