package ai.spicyapi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class ClientEdgeTest {
    private static final String KEY = "fixture-key";
    private static final CreateTaskRequest REQUEST = CreateTaskRequest.of("m", Map.of("prompt", "studio"));
    private static final String QUOTE = """
            {"quoteId":"q","model":"m","estimatedCost":"0.000000001","maxCharge":"1",
             "currency":"USD","quantity":"1","unit":"image","expiresAt":"2036-01-01T00:00:00Z"}""";

    @Test
    void unauthorizedResponseScrubsAllDiagnosticFields() throws Exception {
        try (StubServer server = new StubServer().on("/api/v1/jobs/quote", (req, exchange) ->
                StubServer.respond(exchange, 401, """
                        {"code":40101,"msg":"Invalid Bearer fixture-key","request_id":"req-fixture-key",
                         "data":{"reason":"rejected-fixture-key"}}"""))) {
            SpicyClient client = server.clientBuilder().apiKey(KEY).build();
            SpicyApiException error = assertThrows(SpicyApiException.class, () -> client.quote(REQUEST));
            assertEquals(401, error.httpStatus());
            assertEquals(40101, error.businessCode());
            assertTrue(error.getMessage().contains("Invalid"));
            assertTrue(error.reason().orElseThrow().startsWith("rejected-"));
            assertTrue(error.requestId().startsWith("req-"));
            assertFalse(error.describe().contains(KEY));
            assertEquals(1, server.recorded().size());
        }
    }

    @Test
    void refundedServiceFailureIsNeverReplayed() throws Exception {
        try (StubServer server = new StubServer().on("/api/v1/jobs/createTask", (req, exchange) -> {
            exchange.getResponseHeaders().add("Retry-After", "12");
            StubServer.respond(exchange, 503, """
                    {"code":50302,"msg":"Hold released","request_id":"r-5"}""");
        })) {
            SpicyClient client = server.client();
            SpicyApiException error = assertThrows(SpicyApiException.class,
                    () -> client.createTask(REQUEST, "order-1"));
            assertEquals(503, error.httpStatus());
            assertEquals(50302, error.businessCode());
            assertEquals("r-5", error.requestId());
            assertFalse(error.transientFailure());
            assertEquals(Duration.ofSeconds(12), error.retryAfter().orElseThrow());
            assertEquals(1, server.count("/createTask"));
        }
    }

    @Test
    void badGatewayDoesNotExposeResponseInTheExceptionChain() throws Exception {
        try (StubServer server = new StubServer().on("/api/v1/jobs/quote", (req, exchange) ->
                StubServer.respond(exchange, 502, "fixture-key invalid response"))) {
            SpicyClient client = server.clientBuilder().apiKey(KEY).maxRetries(0).build();
            SpicyProtocolException error = assertThrows(SpicyProtocolException.class, () -> client.quote(REQUEST));
            assertEquals(502, error.httpStatus());
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                assertFalse(cause.toString().contains(KEY));
            }
        }
    }

    @Test
    void requestDeadlineCanExpireBeforeFirstSend() throws Exception {
        AtomicLong ticks = new AtomicLong();
        Clock advancing = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochSecond(ticks.getAndIncrement()); }
        };
        try (StubServer server = new StubServer()) {
            Duration budget = Duration.ofMillis(50);
            SpicyClient client = server.clientBuilder().clock(advancing).requestTimeout(budget).build();
            SpicyTimeoutException error = assertThrows(SpicyTimeoutException.class, () -> client.getTask("t"));
            assertEquals(budget, error.timeout());
            assertTrue(server.recorded().isEmpty());
        }
    }

    @Test
    void invalidQuotesAreRejectedBeforeBinding() throws Exception {
        for (String body : List.of(QUOTE.replace("USD", "EUR"), QUOTE.replace("\"q\"", "\" \""),
                QUOTE.replace("\"0.000000001\"", "0.25"), QUOTE.replace("0.000000001", "0.0000000001"),
                QUOTE.replace("\"maxCharge\":\"1\"", "\"maxCharge\":\"-1\""),
                QUOTE.replace("\"maxCharge\"", "\"expectedCharge\":\"NaN\",\"maxCharge\""))) {
            try (StubServer server = new StubServer().onData("/api/v1/jobs/quote", body)) {
                SpicyClient client = server.client();
                assertThrows(SpicyProtocolException.class, () -> client.quote(REQUEST));
                assertEquals(0, server.count("/createTask"));
            }
        }
    }

    @Test
    void invalidSubmissionCeilingsAreRejectedLocally() {
        for (String bad : List.of("-1", "0.0000000001")) {
            assertThrows(IllegalArgumentException.class,
                    () -> new CreateTaskRequest("m", Map.of(), null, "q", new BigDecimal(bad)));
        }
        assertThrows(IllegalArgumentException.class,
                () -> new CreateTaskRequest("m", Map.of(), null, " ", BigDecimal.ZERO));
        TaskQuote quote = new TaskQuote("q", "m", BigDecimal.ONE, BigDecimal.ONE, "EUR", "1", "image", Instant.EPOCH);
        assertThrows(IllegalArgumentException.class, () -> REQUEST.withQuote(quote));
    }

    @Test
    void nanoUsdAndZeroAreExactDecimalStrings() throws Exception {
        for (String amount : List.of("0", "0.000000001")) {
            CreateTaskRequest request = new CreateTaskRequest("m", Map.of(), null, "q", new BigDecimal(amount));
            String encoded = SpicyClient.newObjectMapper().writeValueAsString(request);
            assertTrue(encoded.contains("\"expectedCost\":\"" + amount + "\""));
        }
    }

    @Test
    void callbackAcceptsExactTimeBoundaryButRejectsOneSecondMore() {
        Clock clock = Clock.fixed(Instant.ofEpochSecond(1000), ZoneOffset.UTC);
        CallbackSignatureVerifier verifier = new CallbackSignatureVerifier("fixture", Duration.ofSeconds(60),
                clock, SpicyClient.newObjectMapper());
        byte[] body = "{\"task_id\":\"t\"}".getBytes(StandardCharsets.UTF_8);
        String valid = CallbackSignatureVerifier.sign("t", 940, body, "fixture");
        assertEquals("t", verifier.verify(body, valid, "940", "1").taskId());
        String old = CallbackSignatureVerifier.sign("t", 939, body, "fixture");
        SpicyWebhookException error = assertThrows(SpicyWebhookException.class,
                () -> verifier.verify(body, old, "939", "1"));
        assertEquals(SpicyWebhookException.Reason.TIMESTAMP_OUTSIDE_TOLERANCE, error.reason());
    }

    @Test
    void normalizesRootWithoutAcceptingHostnamesThatResembleLoopback() {
        assertEquals("http://127.0.0.2:8080/proxy/api/v1",
                Internal.normalizeBaseUrl("  http://127.0.0.2:8080/proxy/api/v1///  "));
        assertEquals("http://[::1]:8080", Internal.normalizeBaseUrl("http://[::1]:8080/"));
        for (String base : List.of("http://127.example.test", "http://127.0.0.1.example.test",
                "https://fixture-key@example.test", "https://example.test/?key=fixture-key")) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> Internal.normalizeBaseUrl(base));
            assertFalse(error.getMessage().contains(KEY));
        }
    }

    @Test
    void modelUploadsMatchExtensionsAndLimits() {
        Map.of("mesh.GLB", "model/gltf-binary", "mesh.obj", "model/obj",
                "mesh.FBX", "model/x-fbx", "mesh.stl", "model/stl").forEach((file, mime) -> {
            UploadContentType type = UploadContentType.fromFileName(file).orElseThrow();
            assertEquals(UploadContentType.fromMediaType(mime), type);
            assertFalse(type.document());
            assertEquals(90L * 1024 * 1024, type.maxBytes());
        });
    }
}
