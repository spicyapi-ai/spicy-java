package ai.spicyapi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * These tests are about money. A submission whose response is lost may have created a task that is
 * billed, so every failure has to leave the caller with what it takes to get that task back: the
 * idempotency key before the task is known, the task ID afterwards.
 */
class PaidCallRecoveryTest {

    private static final String KEY = "order-1";
    private static final String CREATE = "/api/v1/jobs/createTask";
    private static final String RETRY = "/api/v1/jobs/retry";
    private static final String RECORD = "/api/v1/jobs/recordInfo";
    private static final String ACCEPTED = "{\"taskId\":\"job_1\",\"state\":\"queued\",\"estimatedCost\":\"0.20\"}";
    private static final String RUNNING = "{\"taskId\":\"job_1\",\"model\":\"m\",\"state\":\"running\"}";
    private static final String LOCATION = RECORD + "?taskId=job_1";
    private static final CreateTaskRequest REQUEST =
            CreateTaskRequest.of("example/model", Map.of("prompt", "a lighthouse at dusk"));

    /** One scripted response; it may also stall or hang up. */
    @FunctionalInterface
    private interface Answer {
        void give(HttpExchange exchange) throws IOException;
    }

    private static Answer body(int status, String body) {
        return exchange -> StubServer.respond(exchange, status, body);
    }

    private static Answer located(int status, String body) {
        return exchange -> {
            exchange.getResponseHeaders().add("Location", LOCATION);
            StubServer.respond(exchange, status, body);
        };
    }

    private static Answer refuse(int status, int code) {
        return body(status, "{\"code\":" + code + ",\"msg\":\"refused\",\"request_id\":\"req_1\"}");
    }

    private static Answer busy() {
        return exchange -> {
            exchange.getResponseHeaders().add("Retry-After", "2");
            refuse(409, 409).give(exchange);
        };
    }

    private static final Answer DROP = HttpExchange::close;

    private static final Answer STALL = exchange -> {
        try {
            Thread.sleep(700);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        exchange.close();
    };

    /** A success whose headers arrive and whose body is cut off. */
    private static final Answer CUT_OFF = exchange -> {
        exchange.getResponseHeaders().add("Location", LOCATION);
        exchange.sendResponseHeaders(202, 500);
        exchange.getResponseBody().write("{\"code\":200,\"msg\":\"succ".getBytes(StandardCharsets.UTF_8));
        exchange.getResponseBody().flush();
        exchange.close();
    };

    /** Gives the answers in order, repeating the last one. */
    private static StubServer.Responder answers(AtomicInteger calls, Answer... answers) {
        return (request, exchange) -> answers[Math.min(calls.getAndIncrement(), answers.length - 1)].give(exchange);
    }

    /** What one failed submission has to say: may a task exist, which one, and how often was it sent. */
    private record Case(String name, int retries, boolean unknown, String taskId, int calls, Answer... answers) {
    }

    private static final List<Case> CASES = List.of(
            new Case("connection dropped", 0, true, "", 1, DROP),
            new Case("no answer in time", 0, true, "", 1, STALL),
            new Case("500", 0, true, "", 1, refuse(500, 500)),
            new Case("503", 0, true, "", 1, refuse(503, 503)),
            new Case("408", 0, true, "", 1, refuse(408, 408)),
            new Case("a proxy's own 403", 0, true, "", 1, body(403, "<html>blocked</html>")),
            new Case("a proxy's own JSON 403", 0, true, "", 1, body(403, "{\"code\":403,\"msg\":\"blocked\"}")),
            new Case("2xx cut off in the body", 0, true, "job_1", 1, CUT_OFF),
            new Case("2xx that is not JSON", 0, true, "job_1", 1, located(202, "{\"code\":200,\"msg\":\"succ")),
            new Case("2xx that is not JSON and names nothing", 0, true, "", 1, body(202, "{\"code\":200,\"msg\":\"s")),
            new Case("2xx that is not an envelope", 0, true, "", 1, body(200, "[]")),
            new Case("2xx without data", 0, true, "", 1,
                    body(202, "{\"code\":200,\"msg\":\"success\",\"request_id\":\"r\"}")),
            new Case("2xx without a task ID", 0, true, "", 1, body(202, StubServer.envelope("{\"state\":\"queued\"}"))),
            new Case("2xx with one unreadable field", 0, true, "job_1", 1,
                    body(202, StubServer.envelope("{\"deadlineAt\":\"soon\",\"taskId\":\"job_1\"}"))),
            new Case("2xx carrying a refusal", 2, true, "job_1", 1,
                    located(200, "{\"code\":401,\"msg\":\"refused\",\"request_id\":\"r\"}")),
            new Case("2xx carrying a refusal and naming nothing", 2, true, "", 1, refuse(200, 40301)),
            new Case("2xx carrying a refund", 2, true, "job_1", 1,
                    located(200, "{\"code\":50302,\"msg\":\"refunded\",\"request_id\":\"r\"}")),
            new Case("Location on a failure", 0, true, "", 1,
                    located(500, "{\"code\":500,\"msg\":\"failed\",\"request_id\":\"r\"}")),

            new Case("409 while the first request is processed", 2, true, "", 1, busy()),

            new Case("409 key of another request", 2, false, "", 1, refuse(409, 409)),
            new Case("400", 2, false, "", 1, refuse(400, 400)),
            new Case("401", 2, false, "", 1, refuse(401, 401)),
            new Case("402 balance", 2, false, "", 1, refuse(402, SpicyApiException.INSUFFICIENT_BALANCE)),
            new Case("402 spending limit", 2, false, "", 1, refuse(402, SpicyApiException.SPEND_CAP_REACHED)),
            new Case("403", 2, false, "", 1, refuse(403, 403)),
            new Case("403 model", 2, false, "", 1, refuse(403, SpicyApiException.MODEL_NOT_ALLOWED)),
            new Case("403 IP", 2, false, "", 1, refuse(403, SpicyApiException.IP_NOT_ALLOWED)),
            new Case("403 region", 2, false, "", 1, refuse(403, SpicyApiException.REGION_BLOCKED)),
            new Case("403 age", 2, false, "", 1, refuse(403, SpicyApiException.ADULT_CONFIRMATION_REQUIRED)),
            new Case("403 email", 2, false, "", 1, refuse(403, SpicyApiException.EMAIL_NOT_VERIFIED)),
            new Case("409 quote", 2, false, "", 1, refuse(409, 40901)),
            new Case("429 twice", 1, false, "", 2, refuse(429, 429)),
            new Case("no deployment", 1, false, "", 2, refuse(503, 50301)),
            new Case("failed and refunded", 2, false, "", 1, refuse(503, 50302)),

            // A file that is gone is the one refusal whose code, 404, is not its HTTP status, 410.
            new Case("410 file gone", 2, false, "", 1, refuse(410, 404)),
            new Case("a proxy's own 410", 2, true, "", 1, body(410, "<html>gone</html>")),
            new Case("a proxy's own JSON 410", 2, true, "", 1, body(410, "{\"code\":404,\"msg\":\"gone\"}")),
            new Case("410 with another code", 2, true, "", 1, refuse(410, 400)),
            new Case("404 code under another status", 2, true, "", 1, refuse(400, 404)),

            // The refusal speaks for its own attempt only: the one before it may have created the task.
            new Case("dropped, then 410", 1, true, "", 2, DROP, refuse(410, 404)),
            new Case("dropped, then 401", 1, true, "", 2, DROP, refuse(401, 401)),
            new Case("500, then 402", 1, true, "", 2, refuse(500, 500), refuse(402, 40201)),
            new Case("cut off, then 403", 1, true, "job_1", 2, CUT_OFF, refuse(403, 40302)),
            new Case("429, then 500", 1, true, "", 2, refuse(429, 429), refuse(500, 500)));

    private static final Map<String, BiFunction<SpicyClient, String, Object>> PAID_CALLS = Map.of(
            "createTask", (client, key) -> client.createTask(REQUEST, key),
            "retryTask", (client, key) -> client.retryTask("job_source", key),
            "run", (client, key) -> client.run(REQUEST, key));

    @TestFactory
    @DisplayName("a failed submission keeps its key and says whether a task may exist")
    List<DynamicTest> failedSubmission() {
        List<DynamicTest> tests = new ArrayList<>();
        PAID_CALLS.forEach((call, submit) -> CASES.forEach(expected ->
                tests.add(DynamicTest.dynamicTest(call + ": " + expected.name(), () -> {
                    AtomicInteger calls = new AtomicInteger();
                    try (StubServer server = new StubServer()
                            .on(CREATE, answers(calls, expected.answers())).on(RETRY, answers(calls, expected.answers()))) {
                        SpicyClient client = server.clientBuilder().maxRetries(expected.retries())
                                .requestTimeout(Duration.ofMillis(expected.answers()[0] == STALL ? 200 : 5000)).build();
                        SpicyException failure =
                                assertThrows(SpicyException.class, () -> submit.apply(client, KEY));

                        assertEquals(KEY, failure.idempotencyKey());
                        assertEquals(expected.unknown(), failure.outcomeUnknown(), failure.toString());
                        assertEquals(expected.taskId(), failure.taskId());
                        assertEquals(expected.calls(), calls.get());
                        assertEquals(expected.unknown() && expected.taskId().isEmpty(),
                                failure.getMessage().contains(KEY), failure.getMessage());
                        assertEquals(!expected.taskId().isEmpty(),
                                failure.getMessage().contains("do not submit it again"), failure.getMessage());
                        server.recorded().forEach(sent -> assertEquals(KEY, sent.header("Idempotency-Key")));
                    }
                }))));
        return tests;
    }

    @TestFactory
    @DisplayName("without a key one is generated, sent once and handed back")
    List<DynamicTest> generatedKey() {
        List<DynamicTest> tests = new ArrayList<>();
        PAID_CALLS.forEach((call, submit) -> Arrays.asList(null, " ").forEach(key ->
                tests.add(DynamicTest.dynamicTest(call + " with " + (key == null ? "null" : "a blank key"), () -> {
                    AtomicInteger calls = new AtomicInteger();
                    try (StubServer server = new StubServer()
                            .on(CREATE, answers(calls, DROP)).on(RETRY, answers(calls, DROP))) {
                        SpicyClient client = server.client();
                        SpicyException first = assertThrows(SpicyException.class, () -> submit.apply(client, key));
                        SpicyException second = assertThrows(SpicyException.class, () -> submit.apply(client, key));

                        assertEquals(2, calls.get(), "a call without the caller's own key is never resent");
                        assertEquals(server.recorded().get(0).header("Idempotency-Key"), first.idempotencyKey());
                        assertFalse(first.idempotencyKey().isBlank());
                        assertTrue(first.outcomeUnknown());
                        assertNotEquals(first.idempotencyKey(), second.idempotencyKey());
                    }
                }))));
        return tests;
    }

    @Test
    @DisplayName("a submission lost on a reused connection is not resent behind the caller's back")
    void lostOnAReusedConnection() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        try (StubServer server = new StubServer().onData(RECORD, RUNNING)
                .on(CREATE, answers(calls, DROP, refuse(401, 401)))) {
            SpicyClient client = server.client();
            client.getTask("job_1");
            SpicyException failure = assertThrows(SpicyException.class, () -> client.createTask(REQUEST, null));
            assertEquals(1, calls.get());
            assertTrue(failure.outcomeUnknown());
        }
    }

    @Test
    @DisplayName("an exception of a supplied HttpClient keeps its type and carries the way back to the task")
    void suppliedClientThrows() throws Exception {
        AtomicInteger creates = new AtomicInteger();
        try (StubServer server = new StubServer().onData(RECORD, RUNNING)
                .on(CREATE, answers(creates, body(202, StubServer.envelope(ACCEPTED))))) {
            for (String failing : List.of("createTask", "recordInfo")) {
                IllegalStateException thrown = new IllegalStateException("executor is gone");
                SpicyClient client = server.clientBuilder().httpClient(new FailingHttpClient(failing, thrown)).build();
                assertSame(thrown, assertThrows(IllegalStateException.class, () -> client.run(REQUEST, null)));

                assertEquals(1, thrown.getSuppressed().length);
                SpicyException details = assertInstanceOf(SpicyException.class, thrown.getSuppressed()[0]);
                assertEquals(server.last("createTask").header("Idempotency-Key"), details.idempotencyKey());
                boolean submitting = failing.equals("createTask");
                assertEquals(submitting ? "" : "job_1", details.taskId());
                assertEquals(submitting, details.outcomeUnknown());
            }
            assertEquals(2, creates.get());
        }
    }

    /** Delivers every request, then throws for the ones whose path contains {@code failing}. */
    private static final class FailingHttpClient extends HttpClient {

        private final HttpClient real = HttpClient.newHttpClient();
        private final String failing;
        private final RuntimeException thrown;

        FailingHttpClient(String failing, RuntimeException thrown) {
            this.failing = failing;
            this.thrown = thrown;
        }

        @Override
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
                throws IOException, InterruptedException {
            if (request.uri().getPath().contains(failing)) {
                real.send(request, HttpResponse.BodyHandlers.discarding());
                throw thrown;
            }
            return real.send(request, handler);
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                                                                HttpResponse.BodyHandler<T> handler) {
            return real.sendAsync(request, handler);
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                HttpResponse.BodyHandler<T> handler, HttpResponse.PushPromiseHandler<T> push) {
            return real.sendAsync(request, handler, push);
        }

        @Override
        public Optional<CookieHandler> cookieHandler() {
            return real.cookieHandler();
        }

        @Override
        public Optional<Duration> connectTimeout() {
            return real.connectTimeout();
        }

        @Override
        public Redirect followRedirects() {
            return real.followRedirects();
        }

        @Override
        public Optional<ProxySelector> proxy() {
            return real.proxy();
        }

        @Override
        public SSLContext sslContext() {
            return real.sslContext();
        }

        @Override
        public SSLParameters sslParameters() {
            return real.sslParameters();
        }

        @Override
        public Optional<Authenticator> authenticator() {
            return real.authenticator();
        }

        @Override
        public Version version() {
            return real.version();
        }

        @Override
        public Optional<Executor> executor() {
            return real.executor();
        }
    }

    @Test
    @DisplayName("resending under the key from the failure returns the original task")
    void resendUnderTheSameKey() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        try (StubServer server = new StubServer()
                .on(CREATE, answers(calls, DROP, located(202, StubServer.envelope(ACCEPTED))))) {
            SpicyClient client = server.client();
            SpicyException lost = assertThrows(SpicyException.class, () -> client.createTask(REQUEST, null));
            AcceptedTask accepted = client.createTask(REQUEST, lost.idempotencyKey());

            assertEquals("job_1", accepted.taskId());
            assertEquals(server.recorded().get(0).header("Idempotency-Key"),
                    server.recorded().get(1).header("Idempotency-Key"));
            assertEquals(server.recorded().get(0).body(), server.recorded().get(1).body());
        }
    }

    @Test
    @DisplayName("a resend that overtakes the first request is told to wait under the same key")
    void resendOvertakesTheFirstRequest() throws Exception {
        try (StubServer server = new StubServer()
                .on(CREATE, answers(new AtomicInteger(), busy(), located(202, StubServer.envelope(ACCEPTED))))) {
            SpicyClient client = server.client();
            SpicyApiException early = assertThrows(SpicyApiException.class, () -> client.createTask(REQUEST, KEY));
            assertTrue(early.outcomeUnknown());
            assertTrue(early.remediation().contains("wait for Retry-After"), early.remediation());
            assertFalse(early.remediation().contains("fresh key"), early.remediation());
            assertEquals("job_1", client.createTask(REQUEST, early.idempotencyKey()).taskId());
        }
        SpicyApiException conflict = new SpicyApiException("x", 409, 409, "r", null);
        assertTrue(conflict.remediation().contains("different request"), conflict.remediation());
        for (int code : List.of(429, 42901)) {
            String advice = new SpicyApiException("x", 429, code, "r", null).remediation();
            assertTrue(advice.contains("same Idempotency-Key"), advice);
        }
    }

    @Test
    @DisplayName("a task the body does not name is read from Location")
    void taskNamedByLocation() throws Exception {
        try (StubServer server = new StubServer()
                .on(CREATE, answers(new AtomicInteger(), located(202, StubServer.envelope("{\"state\":\"queued\"}"))))) {
            AcceptedTask accepted = server.client().createTask(REQUEST, KEY);
            assertEquals("job_1", accepted.taskId());
            assertEquals(TaskState.QUEUED, accepted.state());
        }
    }

    @TestFactory
    @DisplayName("every failure after acceptance names the task")
    List<DynamicTest> failureAfterAcceptance() {
        Map<String, Answer> polls = Map.of(
                "connection dropped", DROP,
                "401", refuse(401, 401),
                "403", refuse(403, 40302),
                "404", refuse(404, 404),
                "500", refuse(500, 500),
                "not JSON", body(200, "<html>"),
                "unreadable timestamp", body(200, StubServer.envelope("{\"taskId\":\"job_1\",\"createdAt\":\"soon\"}")),
                "unknown state", body(200, StubServer.envelope("{\"taskId\":\"job_1\",\"state\":\"paused\"}")));
        List<DynamicTest> tests = new ArrayList<>();
        polls.forEach((name, poll) -> tests.add(DynamicTest.dynamicTest(name, () -> {
            AtomicInteger creates = new AtomicInteger();
            try (StubServer server = new StubServer()
                    .on(CREATE, answers(creates, located(202, StubServer.envelope(ACCEPTED))))
                    .on(RECORD, answers(new AtomicInteger(), body(200, StubServer.envelope(RUNNING)), poll))) {
                SpicyClient client = server.clientBuilder().maxRetries(0).build();
                SpicyException failure = assertThrows(SpicyException.class, () -> client.run(REQUEST, null));

                assertEquals("job_1", failure.taskId());
                assertEquals(server.first("createTask").header("Idempotency-Key"), failure.idempotencyKey());
                assertFalse(failure.outcomeUnknown(), "the task is known to exist");
                assertTrue(failure.getMessage().contains("do not submit it again"), failure.getMessage());
                assertEquals(1, creates.get());

                SpicyException waiting = assertThrows(SpicyException.class, () -> client.waitForTerminal("job_1"));
                assertEquals("job_1", waiting.taskId());
                assertEquals("", waiting.idempotencyKey());
                assertEquals(failure.getClass(), waiting.getClass());
                // A wait on an ID this key cannot see must not claim that the task exists.
                assertEquals(!name.equals("404"), waiting.getMessage().contains("was created"), waiting.getMessage());
            }
        })));
        return tests;
    }

    @Test
    @DisplayName("an interrupted wait names the task and leaves the interrupt flag set")
    void interruptedWait() throws Exception {
        try (StubServer server = new StubServer()
                .on(CREATE, answers(new AtomicInteger(), body(202, StubServer.envelope(ACCEPTED))))
                .onData(RECORD, RUNNING)) {
            SpicyClient client = server.clientBuilder()
                    .pollInterval(Duration.ofSeconds(10), Duration.ofSeconds(10)).build();
            Thread caller = Thread.currentThread();
            Thread interrupter = new Thread(() -> {
                while (server.count("recordInfo") == 0) {
                    Thread.onSpinWait();
                }
                caller.interrupt();
            });
            interrupter.start();
            SpicyException failure = assertThrows(SpicyTransportException.class, () -> client.run(REQUEST, KEY));
            assertTrue(Thread.interrupted(), "the interrupt flag was swallowed");
            interrupter.join();

            assertEquals("job_1", failure.taskId());
            assertEquals(KEY, failure.idempotencyKey());
        }
    }

    @Test
    @DisplayName("an interrupted submission keeps its key and the interrupt flag")
    void interruptedSubmission() throws Exception {
        try (StubServer server = new StubServer().on(CREATE, answers(new AtomicInteger(), STALL))) {
            Thread.currentThread().interrupt();
            SpicyException failure = assertThrows(SpicyTransportException.class,
                    () -> server.client().createTask(REQUEST, null));
            assertTrue(Thread.interrupted(), "the interrupt flag was swallowed");
            assertFalse(failure.idempotencyKey().isBlank());
            assertTrue(failure.outcomeUnknown());
        }
    }

    @Test
    @DisplayName("a spent wait budget in run carries the task and the key")
    void waitTimeoutInRun() throws Exception {
        try (StubServer server = new StubServer()
                .on(CREATE, answers(new AtomicInteger(), body(202, StubServer.envelope(ACCEPTED))))
                .onData(RECORD, RUNNING)) {
            SpicyClient client = server.clientBuilder().waitTimeout(Duration.ofMillis(1200)).build();
            SpicyWaitTimeoutException failure =
                    assertThrows(SpicyWaitTimeoutException.class, () -> client.run(REQUEST, KEY));
            assertEquals("job_1", failure.taskId());
            assertEquals(KEY, failure.idempotencyKey());
            assertTrue(failure.getMessage().contains("do not submit it again"));
        }
    }

    @Test
    @DisplayName("403 and 402 are told apart by code, and the advice matches")
    void classification() {
        Map<Integer, String> advice = Map.of(
                SpicyApiException.MODEL_NOT_ALLOWED, "may not use this model",
                SpicyApiException.IP_NOT_ALLOWED, "allow list",
                SpicyApiException.REGION_BLOCKED, "where this request came from",
                SpicyApiException.ADULT_CONFIRMATION_REQUIRED, "age-gated example file",
                SpicyApiException.EMAIL_NOT_VERIFIED, "email address",
                403, "lacks the permission");
        advice.forEach((code, text) -> {
            SpicyApiException refused = new SpicyApiException("x", 403, code, "r", null);
            assertTrue(refused.permissionDenied());
            assertFalse(refused.transientFailure());
            assertTrue(refused.remediation().contains(text), refused.remediation());
        });
        for (int code : List.of(SpicyApiException.INSUFFICIENT_BALANCE, SpicyApiException.SPEND_CAP_REACHED)) {
            SpicyApiException refused = new SpicyApiException("x", 402, code, "r", null);
            assertFalse(refused.permissionDenied());
            assertFalse(refused.transientFailure());
        }
        assertTrue(new SpicyApiException("x", 409, 40901, "r", null).remediation().contains("same Idempotency-Key"));
        // JSON from a proxy, without a business code, says nothing about what the key may do.
        SpicyApiException proxy = new SpicyApiException("blocked", 403, 0, "", null);
        assertFalse(proxy.permissionDenied());
        assertFalse(proxy.remediation().contains("permission"), proxy.remediation());
    }

    @Test
    @DisplayName("a refusal only the account holder can clear is sent once and keeps the answer")
    void accountConfirmations() throws Exception {
        String reason = "adult_confirmation_required";
        // The service names no reason for these two today; one it does send is passed through unchanged.
        Map<String, Integer> answers = Map.of(
                "{\"code\":40309,\"msg\":\"refused\",\"request_id\":\"req_1\"}", 40309,
                "{\"code\":40309,\"msg\":\"refused\",\"request_id\":\"req_1\",\"data\":{\"reason\":\"" + reason + "\"}}",
                40309,
                "{\"code\":40310,\"msg\":\"refused\",\"request_id\":\"req_1\"}", 40310);
        for (Map.Entry<String, Integer> answer : answers.entrySet()) {
            for (BiFunction<SpicyClient, String, Object> submit : PAID_CALLS.values()) {
                AtomicInteger calls = new AtomicInteger();
                try (StubServer server = new StubServer().on(CREATE, answers(calls, body(403, answer.getKey())))
                        .on(RETRY, answers(calls, body(403, answer.getKey())))) {
                    SpicyClient client = server.clientBuilder().maxRetries(3).build();
                    SpicyApiException refused =
                            assertThrows(SpicyApiException.class, () -> submit.apply(client, KEY));

                    assertEquals(1, calls.get());
                    assertEquals(403, refused.httpStatus());
                    assertEquals(answer.getValue(), refused.businessCode());
                    assertEquals("refused", refused.getMessage());
                    assertEquals("req_1", refused.requestId());
                    assertEquals(answer.getKey().contains(reason) ? Optional.of(reason) : Optional.empty(),
                            refused.reason());
                    assertFalse(refused.transientFailure());
                    assertFalse(refused.outcomeUnknown());
                }
            }
        }
        String advice = new SpicyApiException("x", 403, 40309, "r", null).remediation();
        assertTrue(advice.contains("view the blurred example"), advice);
        assertTrue(advice.contains("use your own file"), advice);
    }

    @Test
    @DisplayName("a 410 advises a new run instead of a resend, and leaves the advice for a 404 alone")
    void adviceForAFileThatIsGone() throws Exception {
        try (StubServer server = new StubServer().on(CREATE, answers(new AtomicInteger(), refuse(410, 404)))) {
            SpicyApiException gone = assertThrows(SpicyApiException.class,
                    () -> server.client().createTask(REQUEST, KEY));
            assertFalse(gone.transientFailure());
            assertTrue(gone.remediation().contains("Resending does not help"), gone.remediation());
            assertTrue(gone.remediation().contains("run the task again under a new Idempotency-Key"),
                    gone.remediation());
            assertFalse(gone.remediation().contains(KEY), gone.remediation());
        }
        // While waiting, the task is known and billed, so running it again would pay for a second one.
        for (Answer answer : List.of(refuse(410, 404), body(410, "{\"code\":404,\"msg\":\"gone\"}"))) {
            try (StubServer server = new StubServer().on(RECORD, answers(new AtomicInteger(), answer))) {
                SpicyApiException waiting = assertThrows(SpicyApiException.class,
                        () -> server.client().waitForTerminal("job_1"));
                assertTrue(waiting.remediation().contains("do not submit it again"), waiting.remediation());
                assertFalse(waiting.remediation().contains("run the task again"), waiting.remediation());
            }
        }
        // Without a request ID it was not the service that answered, so nothing is known about the file.
        String proxy = new SpicyApiException("x", 410, 404, "", null).remediation();
        assertFalse(proxy.contains("run the task again"), proxy);
        String missing = new SpicyApiException("x", 404, 404, "r", null).remediation();
        assertTrue(missing.startsWith("No such resource"), missing);
    }

    @Test
    @DisplayName("advice for a refusal after an unclear attempt is to get the task back, not to pay again")
    void adviceWhenTheOutcomeIsUnknown() throws Exception {
        try (StubServer server = new StubServer()
                .on(CREATE, answers(new AtomicInteger(), DROP, refuse(402, SpicyApiException.INSUFFICIENT_BALANCE)))) {
            SpicyApiException refused = assertThrows(SpicyApiException.class,
                    () -> server.client().createTask(REQUEST, KEY));
            assertTrue(refused.remediation().contains(KEY), refused.remediation());
            assertFalse(refused.remediation().contains("Add funds"), refused.remediation());
            assertTrue(refused.describe().startsWith("HTTP 402 code 40201 request_id=req_1: refused -> The task may"),
                    refused.describe());
        }
    }

    @Test
    @DisplayName("an unreadable timestamp is a protocol failure, or a malformed delivery")
    void unreadableTimestamp() throws Exception {
        String record = StubServer.envelope("{\"taskId\":\"job_1\",\"createdAt\":\"soon\"}");
        try (StubServer server = new StubServer().on(RECORD, answers(new AtomicInteger(), body(200, record)))) {
            assertThrows(SpicyProtocolException.class, () -> server.client().getTask("job_1"));
        }
        byte[] delivery = record.getBytes(StandardCharsets.UTF_8);
        long now = Instant.now().getEpochSecond();
        SpicyWebhookException malformed = assertThrows(SpicyWebhookException.class,
                () -> new CallbackSignatureVerifier("fixture").verify(delivery,
                        CallbackSignatureVerifier.sign("job_1", now, delivery, "fixture"), Long.toString(now), "2"));
        assertEquals(SpicyWebhookException.Reason.MALFORMED_BODY, malformed.reason());
    }

    @Test
    @DisplayName("errorReason, funding and billingRoute are readable, unknown values included")
    void newTaskFields() throws Exception {
        try (StubServer server = new StubServer().onData(RECORD, """
                {"taskId":"job_1","model":"m","state":"failed","errorCode":"content_rejected",
                 "errorReason":"reason_added_later","cost":"0.20","settled":true,
                 "funding":{"prepaid":"0.15","bonus":"0.05"},"billingRoute":"economy"}""")) {
            TaskRecord task = server.client().getTask("job_1");
            assertEquals(Optional.of(TaskErrorCode.CONTENT_REJECTED), task.failure());
            assertEquals("reason_added_later", task.errorReason());
            assertEquals(new TaskFunding(new BigDecimal("0.15"), new BigDecimal("0.05"), null), task.funding());
            assertEquals("economy", task.billingRoute());
        }
        TaskRecord former = new TaskRecord("t", null, "m", TaskState.RUNNING, null, null, null, null, null, false,
                null, null, null, null, null, null, null, "req_1");
        assertEquals("req_1", former.requestId());
        assertNull(former.errorReason());
        assertNull(former.funding());
        assertNull(former.billingRoute());
    }

    @Test
    @DisplayName("a refused submission keeps its reason, known or not")
    void reasonOfARefusedSubmission() throws Exception {
        for (String reason : List.of("minor_safety", "reason_added_later")) {
            try (StubServer server = new StubServer().on(CREATE, answers(new AtomicInteger(),
                    body(400, "{\"code\":400,\"msg\":\"refused\",\"request_id\":\"r\",\"data\":{\"reason\":\"" + reason
                            + "\"}}")))) {
                SpicyApiException refused = assertThrows(SpicyApiException.class,
                        () -> server.client().createTask(REQUEST, KEY));
                assertEquals(Optional.of(reason), refused.reason());
            }
        }
    }
}
