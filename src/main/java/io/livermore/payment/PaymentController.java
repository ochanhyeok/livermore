package io.livermore.payment;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Payer agent API. */
@RestController
@RequestMapping("/payments")
public class PaymentController {

    private final PaymentService service;
    private final PaymentEngine engine;
    private final PaymentRepository payments;
    private final PaymentEventRepository events;

    public PaymentController(PaymentService service, PaymentEngine engine, PaymentRepository payments,
                             PaymentEventRepository events) {
        this.service = service;
        this.engine = engine;
        this.payments = payments;
        this.events = events;
    }

    public record CreatePaymentRequest(@NotBlank @Size(max = 2000) String task, String receiverUrl) {}

    public record ApproveRequest(String tokenTotalRaw) {}

    @PostMapping
    public ResponseEntity<PaymentView> create(
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestHeader(value = "X-Chaos-Crash-At", required = false) String chaosAt,
            @Valid @RequestBody CreatePaymentRequest req) {
        PaymentService.Created c = service.create(key, req.task(), req.receiverUrl(), chaosAt);
        return ResponseEntity.status(c.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .header("Idempotent-Replayed", String.valueOf(c.replayed()))
                .body(view(c.payment()));
    }

    @PostMapping("/{id}/approve-sign")
    public PaymentView approveSign(@PathVariable String id, @RequestBody(required = false) ApproveRequest req) {
        return view(engine.approveSign(id, req == null ? null : req.tokenTotalRaw()));
    }

    @PostMapping("/{id}/approve-submit")
    public PaymentView approveSubmit(@PathVariable String id, @RequestBody(required = false) ApproveRequest req) {
        return view(engine.approveSubmit(id, req == null ? null : req.tokenTotalRaw()));
    }

    @GetMapping("/{id}")
    public PaymentView get(@PathVariable String id) {
        return view(payments.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND)));
    }

    @GetMapping
    public List<PaymentView> list() {
        return payments.findTop50ByOrderByCreatedAtDesc().stream().map(p -> PaymentView.of(p, null)).toList();
    }

    private PaymentView view(Payment p) {
        return PaymentView.of(p, events.findByPaymentIdOrderByIdAsc(p.getId()));
    }
}
