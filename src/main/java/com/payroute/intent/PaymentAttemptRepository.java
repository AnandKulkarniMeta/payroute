package com.payroute.intent;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PaymentAttemptRepository extends JpaRepository<PaymentAttemptEntity, UUID> {
    List<PaymentAttemptEntity> findByIntentIdOrderByStartedAtAsc(UUID intentId);

    Optional<PaymentAttemptEntity> findFirstByIntentIdAndOperationAndStateOrderByAttemptNoDesc(
            UUID intentId,
            String operation,
            String state
    );

    long countByIntentIdAndOperation(UUID intentId, String operation);
}
