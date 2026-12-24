package com.silvertiger.tradesim.persistence;

/**
 * Replaying a saved account's inputs did not reproduce its saved results: either rows were edited, or the engine's
 * rules changed since the save. Resuming would silently rewrite history, so it is refused.
 */
public class ResumeMismatchException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public ResumeMismatchException(String message) { super(message); }
}
