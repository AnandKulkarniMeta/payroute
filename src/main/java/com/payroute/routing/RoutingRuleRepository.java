package com.payroute.routing;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface RoutingRuleRepository extends JpaRepository<RoutingRuleEntity, UUID> {
    List<RoutingRuleEntity> findByActiveTrueOrderByPriorityAscIdAsc();
}
