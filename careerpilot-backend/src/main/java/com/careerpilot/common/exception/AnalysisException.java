package com.careerpilot.common.exception;

import org.springframework.http.HttpStatus;

public class AnalysisException extends RuntimeException {
    private final HttpStatus status;

    public AnalysisException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus getStatus() {
        return status;
    }
}
