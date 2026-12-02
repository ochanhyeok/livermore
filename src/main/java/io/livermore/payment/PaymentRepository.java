package io.livermore.payment;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface PaymentRepository extends JpaRepository<Payment, String> {

    Optional<Payment> findByIdempotencyKey(String idempotencyKey);

    List<Payment> findByStatusIn(Collection<PaymentStatus> statuses);

    List<Payment> findTop50ByOrderByCreatedAtDesc();

    @Query("select p.status, count(p) from Payment p group by p.status")
    List<Object[]> countByStatus();

    @Query("select coalesce(sum(p.submitCalls), 0) from Payment p")
    long totalSubmitCalls();

    @Query("select count(p) from Payment p where p.submitCalls > 1")
    long paymentsWithMultipleSubmitCalls();
}
