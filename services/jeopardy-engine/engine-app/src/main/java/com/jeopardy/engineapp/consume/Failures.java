package com.jeopardy.engineapp.consume;

import com.mongodb.MongoClientException;
import com.mongodb.MongoException;
import com.mongodb.MongoInterruptedException;
import com.mongodb.MongoNodeIsRecoveringException;
import com.mongodb.MongoNotPrimaryException;
import com.mongodb.MongoSocketException;
import com.mongodb.MongoTimeoutException;
import com.mongodb.MongoExecutionTimeoutException;

/**
 * Infrastructure versus record failures (spec 004, FR-003, FR-004). An infrastructure failure means "this batch can't
 * be processed right now": nothing is committed and the same records are retried. Anything else is about the record
 * itself and is parked, so one bad record never blocks its partition.
 */
public final class Failures {

    private static final String[] LABELS = {
            MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL,
            MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL,
            "RetryableWriteError"};

    private Failures() {
    }

    public static boolean isInfrastructure(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause() == c ? null : c.getCause()) {
            if (c instanceof MongoSocketException || c instanceof MongoTimeoutException
                    || c instanceof MongoNotPrimaryException || c instanceof MongoNodeIsRecoveringException
                    || c instanceof MongoInterruptedException || c instanceof MongoExecutionTimeoutException
                    || c instanceof MongoClientException) {
                return true;
            }
            if (c instanceof MongoException me) {
                for (String label : LABELS) {
                    if (me.hasErrorLabel(label)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** A short reason for a dead letter: exception type and first line of its message, no payload content. */
    public static String reason(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String msg = t.getMessage() == null ? "" : t.getMessage().lines().findFirst().orElse("");
        String text = t.getClass().getSimpleName() + ": " + msg
                + (root != t ? " (cause " + root.getClass().getSimpleName() + ")" : "");
        return text.length() > 500 ? text.substring(0, 500) : text;
    }
}
