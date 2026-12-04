package com.payroute.intent;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface StateTransitionRepository extends JpaRepository<StateTransitionEntity, UUID> {
    List<StateTransitionEntity> findByIntentIdOrderByAtAscIdAsc(UUID intentId);
}
