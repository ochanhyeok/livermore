package io.livermore.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.livermore.config.Json;
import io.livermore.hsp.ChainConfig;
import io.livermore.hsp.HspGateway;
import io.livermore.receiver.Quote;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Domain rules of the Payment aggregate, without Spring or a database. */
class PaymentTest {

    static final Instant NOW = Instant.parse("2026-12-02T12:00:00Z");
    static final String PAY_TO = "0x1111111111111111111111111111111111111111";
    static final String PAYER = "0x2222222222222222222222222222222222222222";

    @Test
    void newQuote_discardsPreviousApprovalAndSignature() {
        Payment p = awaitingSignApproval("100000");
        p.approveSign(NOW, "100000");
        p.signed("0xsig");
        p.expireQuote();

        p.lockQuote(PAYER, prepared("120000", NOW.plusSeconds(600)));

        assertThat(p.getStatus()).isEqualTo(PaymentStatus.AWAITING_SIGN_APPROVAL);
        assertThat(p.signApproved()).isFalse();
        assertThat(p.getSignature()).isNull();
        assertThat(p.getPrepareCount()).isEqualTo(2);
        assertThat(p.getTokenTotalRaw()).isEqualTo("120000");
    }

    @Test
    void signatureWithoutApproval_isRefused() {
        Payment p = awaitingSignApproval("100000");
        assertThatThrownBy(() -> p.signed("0xsig")).hasMessageContaining("without human approval");
    }

    @Test
    void approvalOfADifferentAmount_isRefused() {
        Payment p = awaitingSignApproval("100000");
        assertThatThrownBy(() -> p.approveSign(NOW, "100001"))
                .isInstanceOf(PaymentConflictException.class);
        assertThat(p.signApproved()).isFalse();
    }

    @Test
    void submissionNeedsApprovalSignatureAndMandate() {
        Payment p = awaitingSignApproval("100000");
        p.approveSign(NOW, null);
        p.signed("0xsig");
        p.mandateFinalized(Json.obj().put("jwt", "x"));
        p.awaitSubmitApproval();

        assertThatThrownBy(() -> p.startSubmission(NOW)).hasMessageContaining("cannot submit");

        p.approveSubmit(NOW, "100000");
        p.startSubmission(NOW);
        assertThat(p.getStatus()).isEqualTo(PaymentStatus.SUBMITTING);
        assertThat(p.getSubmitCalls()).isEqualTo(1);
    }

    @Test
    void afterTheFence_theStateMachineHasNoPathBackToSubmission() {
        for (PaymentStatus fenced : PaymentStatus.SUBMIT_FENCED) {
            for (PaymentStatus s : PaymentStatus.values()) {
                if (fenced.canMoveTo(s)) {
                    assertThat(s).as(fenced + " -> " + s)
                            .isNotIn(PaymentStatus.AWAITING_SUBMIT_APPROVAL, PaymentStatus.MANDATE_FINALIZED, PaymentStatus.SIGNED);
                }
            }
        }
    }

    @Test
    void onlySubmittingMayGoBackToQuoting_andNothingAfterIt() {
        assertThat(PaymentStatus.SUBMITTING.canMoveTo(PaymentStatus.QUOTE_EXPIRED)).isTrue();
        assertThat(PaymentStatus.SUBMITTED.canMoveTo(PaymentStatus.QUOTE_EXPIRED)).isFalse();
        assertThat(PaymentStatus.SAFE.canMoveTo(PaymentStatus.QUOTE_EXPIRED)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = {"RECORDED_ONCHAIN", "FAILED", "REJECTED"})
    void terminalStatesHaveNoExit(PaymentStatus s) {
        assertThat(s.terminal()).isTrue();
    }

    @Test
    void gatewayRegression_isIgnored() {
        Payment p = submitted();
        assertThat(p.adoptGatewayStatus(PaymentStatus.SAFE)).isTrue();
        assertThat(p.adoptGatewayStatus(PaymentStatus.SUBMITTED)).isFalse(); // e.g. a stale "included"
        assertThat(p.getStatus()).isEqualTo(PaymentStatus.SAFE);
    }

    @Test
    void illegalTransition_throws() {
        Payment p = awaitingSignApproval("100000");
        assertThatThrownBy(p::startOnchainRecord).hasMessageContaining("illegal transition");
    }

    @Test
    void signatureDeadline_usesTheLaterOfQuoteExpiryAndSignedValidBefore() {
        Instant quoteExpiry = NOW.plusSeconds(300);
        Instant validBefore = NOW.plusSeconds(900);
        Payment p = awaitingSignApproval("100000", quoteExpiry, validBefore);
        assertThat(p.signatureDeadline(NOW)).isEqualTo(validBefore);
        assertThat(p.quoteExpired(quoteExpiry.minusSeconds(20), Duration.ofSeconds(15))).isFalse();
        assertThat(p.quoteExpired(quoteExpiry.minusSeconds(10), Duration.ofSeconds(15))).isTrue();
    }

    // ------------------------------------------------------------------ fixtures

    static Payment requested() {
        Quote q = new Quote("q1", "Livermore", PAY_TO, new BigDecimal("0.10"), "USD", "task", null);
        return Payment.fromQuote("p-1", "key-1", "hash", null, q, "Livermore", null, NOW);
    }

    static Payment awaitingSignApproval(String raw) {
        return awaitingSignApproval(raw, NOW.plusSeconds(300), NOW.plusSeconds(300));
    }

    static Payment awaitingSignApproval(String raw, Instant expiry, Instant validBefore) {
        Payment p = requested();
        p.beginOrderCreation();
        p.orderCreated(new ChainConfig.TokenOption("ethereum-sepolia", "11155111", "USDC", "0xA", 6, "eip3009"),
                new HspGateway.OrderCreated("flow-1", "pr-1", null, null));
        p.lockQuote(PAYER, prepared(raw, expiry, validBefore));
        return p;
    }

    static Payment submitted() {
        Payment p = awaitingSignApproval("100000");
        p.approveSign(NOW, null);
        p.signed("0xsig");
        p.mandateFinalized(Json.obj());
        p.awaitSubmitApproval();
        p.approveSubmit(NOW, null);
        p.startSubmission(NOW);
        p.submitted("payment-submitted");
        return p;
    }

    static HspGateway.Prepared prepared(String raw, Instant expiry) {
        return prepared(raw, expiry, expiry);
    }

    static HspGateway.Prepared prepared(String raw, Instant expiry, Instant validBefore) {
        var eip712 = Json.obj();
        eip712.put("primaryType", "TransferWithAuthorization");
        eip712.putObject("message").put("validBefore", String.valueOf(validBefore.getEpochSecond()));
        return new HspGateway.Prepared(eip712, "cart", raw, expiry.toString(), PAY_TO, PAYER,
                Json.obj(), Json.obj(), Json.obj());
    }
}
