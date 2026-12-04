package com.payroute.common;

import org.springframework.http.HttpStatus;

public class OptimisticConflictException extends ApiProblemException {
    public OptimisticConflictException(String message) {
        super(HttpStatus.CONFLICT, "concurrent_modification", message);
    }
}
