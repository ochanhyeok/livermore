package io.livermore.payment;

import io.livermore.config.LivermoreProperties;
import io.livermore.hsp.HspGateway;
import io.livermore.receiver.Quote;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Payer-side rules, checked twice: on the receiver's USD quote before any order exists, and on
 * the locked token quote from prepare_payment before a human is asked to sign.
 */
@Component
public class PayerPolicy {

    private final BigDecimal maxPerPaymentUsd;
    private final BigDecimal maxGasUsd;

    public PayerPolicy(LivermoreProperties props) {
        this.maxPerPaymentUsd = props.payer().maxPerPaymentUsd();
        this.maxGasUsd = props.payer().maxGasUsd();
    }

    /** Structural problems with the receiver's quote: the request cannot proceed at all. */
    void validateQuote(Quote q) {
        if (q == null || q.payTo() == null || !q.payTo().matches("^0x[0-9a-fA-F]{40}$")) {
            throw InvalidPaymentRequestException.badQuote("receiver quote has no valid pay_to");
        }
        if (q.amountUsd() == null || q.amountUsd().signum() <= 0) {
            throw InvalidPaymentRequestException.badQuote("receiver quote has no positive amount");
        }
        if (q.currency() != null && !"USD".equalsIgnoreCase(q.currency())) {
            throw InvalidPaymentRequestException.badQuote("receiver quote currency must be USD");
        }
    }

    /** Business refusal: a well-formed quote we will not pay. */
    Optional<String> refuseQuote(Quote q) {
        if (q.amountUsd().compareTo(maxPerPaymentUsd) > 0) {
            return Optional.of(q.amountUsd() + " USD exceeds the per-payment cap of " + maxPerPaymentUsd + " USD");
        }
        return Optional.empty();
    }

    Optional<String> refuseLockedQuote(Payment p, String payer, HspGateway.Prepared q) {
        if (q.payTo() != null && !q.payTo().equalsIgnoreCase(p.getPayTo())) {
            return Optional.of("prepare_payment pay_to " + q.payTo() + " differs from the quoted recipient " + p.getPayTo());
        }
        if (q.payer() != null && !q.payer().equalsIgnoreCase(payer)) {
            return Optional.of("prepare_payment payer " + q.payer() + " differs from our wallet " + payer);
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
        BigDecimal limit = maxPerPaymentUsd.add(maxGasUsd);
        BigDecimal amount = new BigDecimal(raw).movePointLeft(p.getTokenDecimals());
        if (amount.compareTo(limit) > 0) {
            return Optional.of("token total " + amount + " exceeds cap " + limit + " (max-per-payment-usd + max-gas-usd)");
        }
        return Optional.empty();
    }

    public BigDecimal maxPerPaymentUsd() {
        return maxPerPaymentUsd;
    }
}
