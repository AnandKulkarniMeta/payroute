package com.payroute.common;

import org.springframework.http.HttpStatus;

public class ConflictException extends ApiProblemException {
    public ConflictException(String errorCode, String message) {
        super(HttpStatus.CONFLICT, errorCode, message);
    }
}
