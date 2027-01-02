package ai.spicyapi;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * A task as the service currently sees it.
 *
 * @param taskId           the task identifier
 * @param sourceTaskId     present when this task was created by an explicit retry
 * @param model            the endpoint this task ran on
 * @param state            the lifecycle state
 * @param input            normalized model input, omitted once retention has redacted it
 * @param output           the result, present once the task has produced one
 * @param errorCode        the identifier to branch on when a task failed
 * @param errorMessage     human-readable failure reason; prose, translated, never to be parsed
 * @param cost             the final charge once {@code settled}, otherwise the amount still held
 * @param settled          whether {@code cost} is final. On success the charge is capped at the
 *                         hold and unused funds are released; a failed or expired task normally
 *                         releases the hold in full. The one exception is a
 *                         {@code content_rejected} task on a model whose page states that such
 *                         refusals are billed, which settles at the accepted estimate
 * @param createdAt        when the task was accepted
 * @param deadlineAt       the service's execution deadline
 * @param completedAt      when the task reached a terminal state
 * @param contentState     whether the content is still stored: {@code present}, {@code expired}
 *                         (retention removed it) or {@code purged} (the account owner destroyed
 *                         it). The two removals are deliberately distinguished
 * @param contentRemovedBy {@code user} or {@code system}, present only once content is gone
 * @param purgedAt         when the content was destroyed, when it was
 * @param retention        the removal schedule for this task's content
 * @param requestId        the {@code X-Request-Id} of the request that created this task, when one
 *                         was recorded. It matches a synchronous text call made through the OpenAI,
 *                         Anthropic or Gemini compatible endpoints to the task that charged it
 * @param errorReason      machine-readable detail for {@code errorCode}, or {@code null} when none was
 *                         reported. {@code minor_safety} means the content was flagged as possibly
 *                         involving a minor. More values may be added: they arrive here unchanged,
 *                         so treat an unknown one like {@code null}
 * @param funding          which funds paid {@code cost}, or {@code null} until the task is settled
 * @param billingRoute     {@code economy} or {@code official}: which price applied, on models with an
 *                         economy route, once the task is settled; {@code null} otherwise
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record TaskRecord(String taskId, String sourceTaskId, String model, TaskState state, JsonNode input,
                         TaskOutput output, TaskErrorCode errorCode, String errorMessage, BigDecimal cost,
                         boolean settled, Instant createdAt, Instant deadlineAt, Instant completedAt,
                         String contentState, String contentRemovedBy, Instant purgedAt,
                         TaskRetention retention, String requestId, String errorReason, TaskFunding funding,
                         String billingRoute) {

    /**
     * The shape this record had before {@code errorReason}, {@code funding} and {@code billingRoute}
     * were added, kept so existing callers still compile.
     *
     * @param taskId           the task identifier
     * @param sourceTaskId     present when this task was created by an explicit retry
     * @param model            the endpoint this task ran on
     * @param state            the lifecycle state
     * @param input            normalized model input
     * @param output           the result
     * @param errorCode        the failure identifier
     * @param errorMessage     human-readable failure reason
     * @param cost             the final charge once {@code settled}, otherwise the amount held
     * @param settled          whether {@code cost} is final
     * @param createdAt        when the task was accepted
     * @param deadlineAt       the service's execution deadline
     * @param completedAt      when the task reached a terminal state
     * @param contentState     whether the content is still stored
     * @param contentRemovedBy who removed the content
     * @param purgedAt         when the content was destroyed
     * @param retention        the removal schedule for this task's content
     * @param requestId        the request that created this task
     */
    public TaskRecord(String taskId, String sourceTaskId, String model, TaskState state, JsonNode input,
                      TaskOutput output, TaskErrorCode errorCode, String errorMessage, BigDecimal cost,
                      boolean settled, Instant createdAt, Instant deadlineAt, Instant completedAt,
                      String contentState, String contentRemovedBy, Instant purgedAt, TaskRetention retention,
                      String requestId) {
        this(taskId, sourceTaskId, model, state, input, output, errorCode, errorMessage, cost, settled,
                createdAt, deadlineAt, completedAt, contentState, contentRemovedBy, purgedAt, retention, requestId,
                null, null, null);
    }

    /**
     * The shape this record had before {@code requestId} was added, kept so existing callers still
     * compile.
     *
     * @param taskId           the task identifier
     * @param sourceTaskId     present when this task was created by an explicit retry
     * @param model            the endpoint this task ran on
     * @param state            the lifecycle state
     * @param input            normalized model input
     * @param output           the result
     * @param errorCode        the failure identifier
     * @param errorMessage     human-readable failure reason
     * @param cost             the final charge once {@code settled}, otherwise the amount held
     * @param settled          whether {@code cost} is final
     * @param createdAt        when the task was accepted
     * @param deadlineAt       the service's execution deadline
     * @param completedAt      when the task reached a terminal state
     * @param contentState     whether the content is still stored
     * @param contentRemovedBy who removed the content
     * @param purgedAt         when the content was destroyed
     * @param retention        the removal schedule for this task's content
     */
    public TaskRecord(String taskId, String sourceTaskId, String model, TaskState state, JsonNode input,
                      TaskOutput output, TaskErrorCode errorCode, String errorMessage, BigDecimal cost,
                      boolean settled, Instant createdAt, Instant deadlineAt, Instant completedAt,
                      String contentState, String contentRemovedBy, Instant purgedAt, TaskRetention retention) {
        this(taskId, sourceTaskId, model, state, input, output, errorCode, errorMessage, cost, settled,
                createdAt, deadlineAt, completedAt, contentState, contentRemovedBy, purgedAt, retention, null);
    }

    /**
     * Whether the task has finished, whatever the outcome.
     *
     * @return true when the task has finished, whatever the outcome
     */
    public boolean terminal() {
        return state != null && state.terminal();
    }

    /**
     * Whether the task finished with a result.
     *
     * @return true when the task finished with a result
     */
    public boolean succeeded() {
        return state == TaskState.SUCCEEDED;
    }

    /**
     * Generated artifacts, empty when there are none or the task has not finished.
     *
     * @return the generated artifacts, empty when there are none
     */
    public List<TaskAsset> assets() {
        return output == null ? List.of() : output.assets();
    }

    /**
     * The answer when the endpoint answers in text.
     *
     * <p>Worth checking before walking {@link #assets()}: a client that only looks for files
     * reports a perfectly successful transcription as having produced nothing.
     *
     * @return the text answer, when the endpoint answers in text
     */
    public Optional<String> outputText() {
        return output == null ? Optional.empty() : Optional.ofNullable(output.text());
    }

    /**
     * The structured transcript of a speech-to-text task, with timing and language.
     *
     * <p>{@link #outputText()} still holds the plain transcript; this is present only on
     * endpoints that report timing.
     *
     * @return the transcript, or empty when the task has none
     */
    public Optional<TaskTranscript> transcript() {
        return output == null ? Optional.empty() : Optional.ofNullable(output.transcript());
    }

    /**
     * The failure identifier, present only on a failed task.
     *
     * @return the error code, or empty when the task did not fail
     */
    public Optional<TaskErrorCode> failure() {
        return Optional.ofNullable(errorCode);
    }

    /**
     * The task this one was retried from, when it was a retry.
     *
     * @return the source task identifier, or empty when this task was not a retry
     */
    public Optional<String> sourceTask() {
        return Optional.ofNullable(sourceTaskId);
    }
}
