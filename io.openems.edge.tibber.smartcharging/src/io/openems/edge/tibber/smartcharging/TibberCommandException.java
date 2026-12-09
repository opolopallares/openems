package io.openems.edge.tibber.smartcharging;

public final class TibberCommandException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public enum Outcome {

        /**
         * No mutation was submitted.
         */
        NOT_EXECUTED,

        /**
         * Mutation submitted, but its outcome is unknown.
         */
        OUTCOME_UNKNOWN,

        /**
         * Mutation acknowledged, but final state not confirmed.
         */
        ACKNOWLEDGED
    }

    private final Outcome outcome;

    public TibberCommandException(Outcome outcome, Throwable cause) {
        super("Tibber command failed: " + outcome.name(), cause);
        this.outcome = outcome;
    }

    public Outcome getOutcome() {
        return this.outcome;
    }

    public static Throwable unwrap(Throwable error) {
        while ((error instanceof java.util.concurrent.CompletionException
                || error instanceof java.util.concurrent.ExecutionException)
                && error.getCause() != null) {
            error = error.getCause();
        }
        return error;
    }
}
