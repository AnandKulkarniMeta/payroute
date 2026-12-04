package com.payroute.common;

import org.springframework.http.HttpStatus;

public class IllegalStateTransitionException extends ApiProblemException {
    public IllegalStateTransitionException(String message) {
        super(HttpStatus.CONFLICT, "illegal_state_transition", message);
    }
}
