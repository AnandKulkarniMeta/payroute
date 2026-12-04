package com.payroute.intent;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface PaymentIntentRepository extends JpaRepository<PaymentIntentEntity, UUID> {

    Optional<PaymentIntentEntity> findByIdAndMerchantId(UUID id, UUID merchantId);

    Optional<PaymentIntentEntity> findByMerchantIdAndIdempotencyKey(UUID merchantId, String idempotencyKey);
}
