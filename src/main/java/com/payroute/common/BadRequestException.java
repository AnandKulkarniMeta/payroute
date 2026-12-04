package com.payroute.common;

import org.springframework.http.HttpStatus;

public class BadRequestException extends ApiProblemException {
    public BadRequestException(String errorCode, String message) {
        super(HttpStatus.BAD_REQUEST, errorCode, message);
    }
}
