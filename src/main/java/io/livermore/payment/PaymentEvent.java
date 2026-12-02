package io.livermore.payment;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import java.time.Instant;

/** Append-only audit trail of transitions and notable events. */
@Entity
@Table(name = "payment_event", indexes = @Index(columnList = "paymentId"))
public class PaymentEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false)
    private String paymentId;
    @Enumerated(EnumType.STRING)
    private PaymentStatus fromStatus;
    @Enumerated(EnumType.STRING)
    private PaymentStatus toStatus;
    @Lob
    private String note;
    private Instant at;

    protected PaymentEvent() {}

    public PaymentEvent(String paymentId, PaymentStatus from, PaymentStatus to, String note) {
        this.paymentId = paymentId;
        this.fromStatus = from;
        this.toStatus = to;
        this.note = note;
        this.at = Instant.now();
    }

    public Long getId() { return id; }
    public String getPaymentId() { return paymentId; }
    public PaymentStatus getFromStatus() { return fromStatus; }
    public PaymentStatus getToStatus() { return toStatus; }
    public String getNote() { return note; }
    public Instant getAt() { return at; }
}
