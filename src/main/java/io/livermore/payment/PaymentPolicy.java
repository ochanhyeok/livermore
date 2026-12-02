package io.livermore.payment;

import io.livermore.config.LivermoreProperties;
import io.livermore.hsp.HspGateway;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Optional;

/** Payer-side checks on a locked quote before a human is even asked to sign. */
final class PaymentPolicy {

    private PaymentPolicy() {}

    static Optional<String> check(Payment p, HspGateway.Prepared q, LivermoreProperties.Payer cfg) {
        if (q.payTo() != null && !q.payTo().equalsIgnoreCase(p.getPayTo())) {
            return Optional.of("prepare_payment pay_to " + q.payTo() + " differs from the quoted recipient " + p.getPayTo());
        }
        if (q.payer() != null && !q.payer().equalsIgnoreCase(p.getPayer())) {
            return Optional.of("prepare_payment payer " + q.payer() + " differs from our wallet " + p.getPayer());
        }
        BigInteger raw;
        try {
            raw = new BigInteger(q.tokenTotalRaw());
        } catch (NumberFormatException e) {
            return Optional.of("token_total_raw is not an integer: " + q.tokenTotalRaw());
        }
        if (raw.signum() <= 0) {
            return Optional.of("token_total_raw must be positive");
        }
        BigDecimal limit = cfg.maxPerPaymentUsd().add(cfg.maxGasUsd());
        BigDecimal amount = new BigDecimal(raw).movePointLeft(p.getTokenDecimals());
        if (amount.compareTo(limit) > 0) {
            return Optional.of("token total " + amount + " exceeds per-payment cap " + limit
                    + " (max-per-payment-usd + max-gas-usd)");
        }
        return Optional.empty();
    }

    static String human(Payment p) {
        return new BigDecimal(new BigInteger(p.getTokenTotalRaw())).movePointLeft(p.getTokenDecimals()).toPlainString();
    }
}
