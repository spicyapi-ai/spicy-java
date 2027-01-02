package ai.spicyapi;

import java.util.Locale;

/**
 * Base of the client's error taxonomy.
 *
 * <p>Sealed, so {@code switch} over it is exhaustive and a new failure category added in a
 * future release is a compile error at the call site rather than a silent fall-through.
 *
 * <p>The {@code permits} clause is written out because the subclasses live in files of their own.
 * A sealed hierarchy declared across several files has to name its members explicitly; the
 * implicit form is only available when they are nested in the same source file.
 *
 * <p>A failure of a paid call also carries what it takes to recover without paying twice:
 * {@link #taskId()} once a task exists, {@link #idempotencyKey()} from the moment a submission is
 * attempted, and {@link #outcomeUnknown()} when the submission got no clear answer.
 */
public abstract sealed class SpicyException extends RuntimeException
        permits SpicyApiException, SpicyProtocolException, SpicyTransportException,
                SpicyWaitTimeoutException, SpicyUploadException, SpicyWebhookException {

    private static final long serialVersionUID = 1L;

    /**
     * @serial the created task this failure belongs to, or null
     */
    private String createdTaskId;
    /**
     * @serial the key the submission was sent under, or null
     */
    private String submissionKey;
    /**
     * @serial whether the submission may have created a task without a clear answer
     */
    private boolean unclearOutcome;
    /**
     * @serial what to do next when a task exists or may exist, or null
     */
    private String recovery;

    SpicyException(String message) {
        super(message);
    }

    SpicyException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * The task this failure belongs to, when one is known. It keeps running and is billed normally:
     * read it with {@link SpicyClient#getTask(String)} or
     * {@link SpicyClient#waitForTerminal(String)}, and do not submit the request again.
     *
     * <p>Every failure {@link SpicyClient#run(CreateTaskRequest, String) run} raises after the task
     * was accepted carries it, and so does every failure of {@code waitForTerminal}. A failed
     * submission carries it when the response was damaged but still named the task.
     *
     * @return the task identifier, or an empty string when none is known
     */
    public String taskId() {
        return createdTaskId == null ? "" : createdTaskId;
    }

    /**
     * The {@code Idempotency-Key} the submission was sent under, including one this client generated
     * because the caller passed none.
     *
     * <p>Set on every failure of {@code createTask}, {@code retryTask} and {@code run} that is a
     * {@link SpicyException}. For 24 hours, and with the same API key, sending the same request under
     * this key again returns the original task instead of creating a second one.
     *
     * @return the key, or an empty string when the failure does not concern a submission
     */
    public String idempotencyKey() {
        return submissionKey == null ? "" : submissionKey;
    }

    /**
     * Whether the submission may have created a task although it failed.
     *
     * <p>False only when nothing was sent, when the service confirmed that the submission left nothing
     * to pay for, or when the failure is not about a submission at all. It is true after a timeout, a
     * dropped connection, an interrupt, a 408, a 5xx, an unreadable response, an answer that did not
     * come from the service itself, and a 409 with {@code Retry-After}, which means an earlier request
     * under the same key is still being processed. It stays true when a later attempt was refused,
     * because that refusal says nothing about the earlier attempt. While it is true, keep
     * {@link #idempotencyKey()} and send the same request again under it. It covers one call: when that
     * resend is refused, the task from the first call may still exist, so keep the key.
     *
     * @return true when a task may exist
     */
    public boolean outcomeUnknown() {
        return unclearOutcome;
    }

    /**
     * What failed, followed by how to get the task back when one exists or may exist.
     *
     * @return the message
     */
    @Override
    public String getMessage() {
        return recovery == null ? super.getMessage() : super.getMessage() + "; " + recovery;
    }

    /** The message without the recovery advice. */
    final String originalMessage() {
        return super.getMessage();
    }

    /** The recovery advice as a sentence of its own, or null when there is nothing to recover. */
    final String recoveryAdvice() {
        return recovery == null
                ? null
                : recovery.substring(0, 1).toUpperCase(Locale.ROOT) + recovery.substring(1) + ".";
    }

    /** Marks a failed submission; {@code taskId} is empty unless the response named the task. */
    final SpicyException duringSubmission(String idempotencyKey, String taskId, boolean outcomeUnknown) {
        submissionKey = idempotencyKey;
        unclearOutcome = outcomeUnknown;
        if (!taskId.isEmpty()) {
            createdTaskId = taskId;
            recovery = billedTask(taskId);
        } else if (outcomeUnknown && this instanceof SpicyApiException refused && refused.stillProcessing()) {
            recovery = "an earlier request with this key is still being processed: wait for Retry-After, then send"
                    + " the same request again with the same idempotency key " + idempotencyKey
                    + " to get its task without paying twice";
        } else if (outcomeUnknown) {
            recovery = "the task may have been created: send the same request again with the same idempotency key "
                    + idempotencyKey + " to get the original task back without paying twice";
        }
        return this;
    }

    /** Marks a failure raised while waiting for a task the caller named. */
    final SpicyException whileWaiting(String taskId) {
        createdTaskId = taskId;
        // A mistyped ID lands here as a 404, so claiming that the task exists would be wrong.
        recovery = this instanceof SpicyApiException refused && refused.httpStatus() == 404
                ? "no task " + taskId + " was found for this API key: check the ID, and that this is the key that"
                        + " created it, before submitting anything again"
                : billedTask(taskId);
        return this;
    }

    /** Marks a failure raised after this client saw the task accepted. */
    final SpicyException afterAcceptance(String taskId, String idempotencyKey) {
        createdTaskId = taskId;
        submissionKey = idempotencyKey;
        recovery = billedTask(taskId);
        return this;
    }

    private static String billedTask(String taskId) {
        return "task " + taskId + " was created and is billed as usual: read its result with that ID and do not"
                + " submit it again";
    }
}
