package com.payroute.common;

import org.springframework.http.HttpStatus;

public class ResourceNotFoundException extends ApiProblemException {
    public ResourceNotFoundException(String errorCode, String message) {
        super(HttpStatus.NOT_FOUND, errorCode, message);
    }
}
