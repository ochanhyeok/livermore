package io.livermore.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.livermore.config.LivermoreProperties;
import io.livermore.hsp.HspException;
import io.livermore.hsp.MockHspGateway;
import io.livermore.hsp.MockOrder;
import io.livermore.hsp.MockOrderRepository;
import io.livermore.receiver.Quote;
import io.livermore.receiver.QuoteClient;
import io.livermore.support.MutableClock;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

/**
 * End-to-end payer flow against the mock gateway, H2 and the real state machine.
 * Crashes are injected with Chaos (exception instead of JVM halt) and a "restart" is
 * simulated by running the startup recovery on the persisted state.
 */
@SpringBootTest
@ActiveProfiles("test")
class PaymentFlowIntegrationTest {

    static final MutableClock CLOCK = new MutableClock(Instant.parse("2026-12-02T12:00:00Z"));

    @TestConfiguration
    static class Config {
        @Bean
        @Primary
        Clock testClock() {
            return CLOCK;
        }

        @Bean
        @Primary
        QuoteClient stubQuotes(LivermoreProperties props) {
            return new QuoteClient(props) {
                @Override
                public Quote requestQuote(String receiverBaseUrl, String task) {
                    BigDecimal amount = task.startsWith("EXPENSIVE") ? new BigDecimal("5.00") : new BigDecimal("0.10");
                    return new Quote("q_" + UUID.randomUUID(), "Livermore",
                            "0x1111111111111111111111111111111111111111", amount, "USD", task, null);
                }
            };
        }
    }

    @Autowired PaymentService service;
    @Autowired PaymentEngine engine;
    @Autowired RecoveryWorker recovery;
    @Autowired PaymentRepository payments;
    @Autowired MockOrderRepository mockOrders;
    @MockitoSpyBean MockHspGateway gateway;

    @Test
    void happyPath_requiresTwoHumanApprovals_andSubmitsExactlyOnce() {
        Payment p = create("translate a paragraph", null);
        assertThat(p.getStatus()).isEqualTo(PaymentStatus.AWAITING_SIGN_APPROVAL);
        assertThat(p.getSignature()).isNull();
        assertThat(p.getTokenTotalRaw()).isEqualTo("100000"); // 0.10 USDC, 6 decimals

        p = engine.approveSign(p.getId(), p.getTokenTotalRaw());
        assertThat(p.getStatus()).isEqualTo(PaymentStatus.AWAITING_SUBMIT_APPROVAL);
        assertThat(p.getSignature()).startsWith("0x").hasSize(132);

        p = engine.approveSubmit(p.getId(), p.getTokenTotalRaw());
        assertThat(p.getStatus()).isEqualTo(PaymentStatus.SUBMITTED);

        p = pollUntilSettled(p);
        assertThat(p.getStatus()).isEqualTo(PaymentStatus.FINALIZED); // registry disabled in tests
        assertThat(p.getAttributionVerified()).isTrue();
        assertThat(p.getSubmitCalls()).isEqualTo(1);
        assertThat(gatewayOrder(p).getSubmitCalls()).isEqualTo(1);
    }

    @Test
    void sameIdempotencyKey_returnsSamePayment_andCreatesOneOrder() {
        String key = UUID.randomUUID().toString();
        PaymentService.Created first = service.create(key, "summarize", null, null);
        PaymentService.Created second = service.create(key, "summarize", null, null);

        assertThat(first.replayed()).isFalse();
        assertThat(second.replayed()).isTrue();
        assertThat(second.payment().getId()).isEqualTo(first.payment().getId());
        assertThat(mockOrders.findAll()).filteredOn(o -> o.getFlowId().equals(first.payment().getFlowId())).hasSize(1);
    }

    @Test
    void sameIdempotencyKey_withDifferentBody_isRefused() {
        String key = UUID.randomUUID().toString();
        service.create(key, "task A", null, null);
        assertThatThrownBy(() -> service.create(key, "task B", null, null))
                .isInstanceOf(PaymentConflictException.class)
                .hasMessageContaining("different request");
    }

    @Test
    void concurrentRequestsWithSameKey_produceOnePayment() throws Exception {
        String key = UUID.randomUUID().toString();
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            Callable<String> call = () -> {
                start.await();
                return service.create(key, "race", null, null).payment().getId();
            };
            results.add(pool.submit(call));
        }
        start.countDown();
        Set<String> ids = ConcurrentHashMap.newKeySet();
        for (Future<String> f : results) {
            ids.add(f.get());
        }
        pool.shutdown();
        assertThat(ids).hasSize(1);
        assertThat(payments.findByIdempotencyKey(key)).isPresent();
    }

    @Test
    void crashAfterSubmitReachedGateway_recoveryQueriesAndNeverResubmits() {
        Payment p = create("crash after submit", Chaos.AFTER_SUBMIT);
        p = engine.approveSign(p.getId(), p.getTokenTotalRaw());
        String id = p.getId();

        assertThatThrownBy(() -> engine.approveSubmit(id, null)).isInstanceOf(Chaos.SimulatedCrash.class);

        Payment afterCrash = payments.findById(id).orElseThrow();
        assertThat(afterCrash.getStatus()).isEqualTo(PaymentStatus.SUBMITTING); // we never saw the answer
        assertThat(gatewayOrder(afterCrash).getSubmitCalls()).isEqualTo(1);   // but the gateway got it

        recovery.recoverOnStartup(); // process restarted

        Payment recovered = payments.findById(id).orElseThrow();
        assertThat(recovered.getStatus()).isEqualTo(PaymentStatus.SUBMITTED);
        recovered = pollUntilSettled(recovered);
        assertThat(recovered.getStatus()).isEqualTo(PaymentStatus.FINALIZED);
        assertThat(recovered.getSubmitCalls()).isEqualTo(1);
        assertThat(gatewayOrder(recovered).getSubmitCalls()).isEqualTo(1);
    }

    @Test
    void crashBeforeSubmitLeftGateway_waitsForSignatureExpiry_thenRequotesAndPaysOnce() {
        Payment p = create("crash before submit", Chaos.BEFORE_SUBMIT);
        p = engine.approveSign(p.getId(), p.getTokenTotalRaw());
        String id = p.getId();
        String firstSignature = p.getSignature();

        assertThatThrownBy(() -> engine.approveSubmit(id, null)).isInstanceOf(Chaos.SimulatedCrash.class);
        assertThat(payments.findById(id).orElseThrow().getStatus()).isEqualTo(PaymentStatus.SUBMITTING);

        recovery.recoverOnStartup();
        Payment waiting = payments.findById(id).orElseThrow();
        assertThat(waiting.getStatus()).as("old signature may still be valid: do not re-quote yet")
                .isEqualTo(PaymentStatus.SUBMITTING);
        assertThat(gatewayOrder(waiting).getSubmitCalls()).isZero();

        CLOCK.advance(Duration.ofMinutes(7)); // past quote expiry + grace
        Payment requoted = engine.advance(id);
        assertThat(requoted.getStatus()).isEqualTo(PaymentStatus.AWAITING_SIGN_APPROVAL);
        assertThat(requoted.getPrepareCount()).isEqualTo(2);
        assertThat(requoted.getSignature()).isNull();

        requoted = engine.approveSign(id, requoted.getTokenTotalRaw());
        assertThat(requoted.getSignature()).isNotEqualTo(firstSignature);
        requoted = engine.approveSubmit(id, requoted.getTokenTotalRaw());
        Payment done = pollUntilSettled(requoted);
        assertThat(done.getStatus()).isEqualTo(PaymentStatus.FINALIZED);
        assertThat(gatewayOrder(done).getSubmitCalls()).isEqualTo(1);
    }

    @Test
    void crashAfterSigning_resumesFromSignedState() {
        Payment p = create("crash after sign", Chaos.AFTER_SIGN);
        String id = p.getId();
        assertThatThrownBy(() -> engine.approveSign(id, null)).isInstanceOf(Chaos.SimulatedCrash.class);
        assertThat(payments.findById(id).orElseThrow().getStatus()).isEqualTo(PaymentStatus.SIGNED);

        recovery.recoverOnStartup();
        assertThat(payments.findById(id).orElseThrow().getStatus()).isEqualTo(PaymentStatus.AWAITING_SUBMIT_APPROVAL);
    }

    @Test
    void expiredQuote_isRequotedAndNeedsFreshApproval() {
        Payment p = create("slow human", null);
        String oldRaw = p.getTokenTotalRaw();
        CLOCK.advance(Duration.ofMinutes(6));

        Payment after = engine.approveSign(p.getId(), oldRaw);

        assertThat(after.getStatus()).isEqualTo(PaymentStatus.AWAITING_SIGN_APPROVAL);
        assertThat(after.getPrepareCount()).isEqualTo(2);
        assertThat(after.getSignApprovedAt()).as("approval of the old quote must not carry over").isNull();
        assertThat(after.getSignature()).isNull();
    }

    @Test
    void approvalWithStaleAmount_isRejected() {
        Payment p = create("stale approval", null);
        assertThatThrownBy(() -> engine.approveSign(p.getId(), "999"))
                .isInstanceOf(PaymentConflictException.class)
                .hasMessageContaining("re-quoted");
    }

    @Test
    void approvalInWrongState_isRejected() {
        Payment p = create("wrong state", null);
        assertThatThrownBy(() -> engine.approveSubmit(p.getId(), null))
                .isInstanceOf(PaymentConflictException.class)
                .hasMessageContaining("AWAITING_SIGN_APPROVAL");
    }

    @Test
    void quoteOverCap_isRejected_withoutCreatingAnOrder() {
        long ordersBefore = mockOrders.count();
        Payment p = create("EXPENSIVE task", null);
        assertThat(p.getStatus()).isEqualTo(PaymentStatus.REJECTED);
        assertThat(p.getFlowId()).isNull();
        assertThat(mockOrders.count()).isEqualTo(ordersBefore);
    }

    @Test
    void createOrderRefusedByGateway_failsOnce_andRecoveryDoesNotRetry() {
        doThrow(HspException.fromToolError("create_order: gateway status 400: code 10001: invalid request parameters"))
                .when(gateway).createOrder(anyString(), anyString(), any());
        try {
            Payment p = create("refused order", null);
            assertThat(p.getStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(p.getHspStatusReason()).contains("invalid request parameters");

            recovery.recoverOnStartup();
            assertThat(payments.findById(p.getId()).orElseThrow().getStatus()).isEqualTo(PaymentStatus.FAILED);
            org.mockito.Mockito.verify(gateway, org.mockito.Mockito.times(1)).createOrder(anyString(), anyString(), any());
        } finally {
            doCallRealMethod().when(gateway).createOrder(anyString(), anyString(), any());
        }
    }

    private Payment create(String task, String chaosAt) {
        return service.create(UUID.randomUUID().toString(), task, null, chaosAt).payment();
    }

    private Payment pollUntilSettled(Payment p) {
        for (int i = 0; i < 10 && !p.getStatus().terminal() && p.getStatus() != PaymentStatus.FINALIZED; i++) {
            CLOCK.advance(Duration.ofSeconds(16));
            p = engine.advance(p.getId());
        }
        return p;
    }

    private MockOrder gatewayOrder(Payment p) {
        return mockOrders.findById(p.getFlowId()).orElseThrow();
    }
}
