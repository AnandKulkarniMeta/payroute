package com.payroute;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Entry point for the PayRoute modular monolith payment orchestration service.
 */
@SpringBootApplication
@EnableScheduling
public class PayRouteApplication {

    public static void main(String[] args) {
        SpringApplication.run(PayRouteApplication.class, args);
    }
}
