package com.payroute.common;

import org.springframework.http.HttpStatus;

/**
 * Base exception translated to RFC 9457 application/problem+json responses.
 */
public abstract class ApiProblemException extends RuntimeException {

    private final HttpStatus status;
    private final String errorCode;

    protected ApiProblemException(HttpStatus status, String errorCode, String message) {
        super(message);
        this.status = status;
        this.errorCode = errorCode;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getErrorCode() {
        return errorCode;
    }
}
