package com.example.router.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

public class RouterException extends RuntimeException {

    private final HttpStatus status;

    public RouterException(String message, HttpStatus status) {
        super(message);
        this.status = status;
    }

    public HttpStatus getStatus() {
        return status;
    }

    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public static class NoHealthyReplicaException extends RouterException {
        public NoHealthyReplicaException() {
            super("No healthy replicas available", HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public static class SystemOverloadedException extends RouterException {
        public SystemOverloadedException(int queueDepth, int maxQueueDepth) {
            super("System overloaded: total queue depth %d / %d".formatted(queueDepth, maxQueueDepth),
                    HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    @ResponseStatus(HttpStatus.TOO_MANY_REQUESTS)
    public static class RateLimitExceededException extends RouterException {
        public RateLimitExceededException(String clientId) {
            super("Rate limit exceeded for client: " + clientId, HttpStatus.TOO_MANY_REQUESTS);
        }
    }

    @ResponseStatus(HttpStatus.BAD_GATEWAY)
    public static class ReplicaUnavailableException extends RouterException {
        public ReplicaUnavailableException(String replicaId) {
            super("Replica unavailable (circuit open): " + replicaId, HttpStatus.BAD_GATEWAY);
        }
    }

    @ResponseStatus(HttpStatus.GATEWAY_TIMEOUT)
    public static class RequestTimeoutException extends RouterException {
        public RequestTimeoutException(String replicaId) {
            super("Request timed out on replica: " + replicaId, HttpStatus.GATEWAY_TIMEOUT);
        }
    }
}
