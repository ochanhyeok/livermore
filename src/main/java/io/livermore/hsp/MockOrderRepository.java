package io.livermore.hsp;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface MockOrderRepository extends JpaRepository<MockOrder, String> {

    Optional<MockOrder> findByCartHash(String cartHash);

    @Query("select coalesce(sum(o.submitCalls), 0) from MockOrder o")
    long totalSubmitCalls();

    @Query("select count(o) from MockOrder o where o.submitCalls > 1")
    long ordersWithDuplicateSubmits();
}
