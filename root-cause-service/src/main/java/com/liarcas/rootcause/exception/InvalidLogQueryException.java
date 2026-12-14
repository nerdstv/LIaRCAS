package com.liarcas.rootcause.exception;

/**
 * Signals that caller-supplied log query filters or pagination parameters are invalid.
 */
public class InvalidLogQueryException extends RuntimeException {

    /**
     * Creates an exception describing the invalid query input.
     *
     * @param message client-facing description of the problem
     */
    public InvalidLogQueryException(String message) {
        super(message);
    }
}
