package com.knowledge.assistant.agent.config;

import com.knowledge.assistant.common.exception.AiServiceException;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.ai.retry.autoconfigure.SpringAiRetryAutoConfiguration;
import org.springframework.ai.retry.autoconfigure.SpringAiRetryProperties;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.web.client.RestClientAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.client.ClientHttpRequestFactories;
import org.springframework.boot.web.client.ClientHttpRequestFactorySettings;
import org.springframework.context.ApplicationContext;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Guards the HTTP guardrail for Spring AI blocking calls: adding a timeout must not swap
 * the HTTP transport, and a timeout must fail fast instead of being multiplied by
 * Spring AI's default retry template (10 attempts, minutes of backoff).
 */
class RestClientTimeoutConfigTest {

    private static final int CONNECT_TIMEOUT_MILLIS = 10_000;
    private static final int READ_TIMEOUT_MILLIS = 300_000;
    /** Shortest backoff Spring Retry accepts (max must exceed initial): 10 attempts take a few ms. */
    private static final Duration MINIMAL_INITIAL_BACKOFF = Duration.ofMillis(1);
    private static final Duration MINIMAL_MAX_BACKOFF = Duration.ofMillis(2);
    private static final Duration SHORT_READ_TIMEOUT = Duration.ofMillis(500);
    /** Longer than SHORT_READ_TIMEOUT plus slack: a request cut off by the read timeout is well inside it. */
    private static final Duration SERVER_DELAY = Duration.ofSeconds(2);
    private static final Duration CUT_OFF_LIMIT = SERVER_DELAY.minusMillis(500);
    /**
     * A stalled body is cut off by one read timeout, and closing the stalled response
     * afterwards can cost a few more, so the limit is several read timeouts.
     */
    private static final Duration BODY_STALL = Duration.ofSeconds(6);
    private static final Duration BODY_CUT_OFF_LIMIT = BODY_STALL.dividedBy(2);

    private final RestClient.Builder builder = customizedBuilder();

    private static RestClient.Builder customizedBuilder() {
        RestClient.Builder builder = RestClient.builder();
        new RestClientTimeoutConfig().restClientTimeoutCustomizer().customize(builder);
        return builder;
    }

    @Test
    @DisplayName("Adding timeouts should keep the HTTP transport Boot picks for the autoconfigured RestClient.Builder")
    void shouldKeepBootTransportOnAutoconfiguredBuilder() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RestClientAutoConfiguration.class));
        AtomicReference<Class<?>> transportBefore = new AtomicReference<>();
        runner.run(context -> transportBefore.set(requestFactory(context).getClass()));

        runner.withUserConfiguration(RestClientTimeoutConfig.class).run(context -> {
            ClientHttpRequestFactory factory = requestFactory(context);
            assertEquals(transportBefore.get(), factory.getClass(),
                    "adding a timeout must not swap the HTTP transport");
            // Spring 6.1 exposes no getters here, so read back the fields it was configured with
            assertEquals(CONNECT_TIMEOUT_MILLIS, ReflectionTestUtils.getField(factory, "connectTimeout"));
            assertEquals(READ_TIMEOUT_MILLIS, ReflectionTestUtils.getField(factory, "readTimeout"));
        });
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("timeouts")
    void shouldFailFastOnTimeoutWithoutRetry(IOException timeout) {
        assertFailsFast(builder, timeout);
    }

    /**
     * The shapes a timeout arrives in from the transport behind RestClient: waiting for
     * the response, or connecting.
     */
    static Stream<IOException> timeouts() {
        return Stream.of(
                new SocketTimeoutException("Read timed out"),
                new SocketTimeoutException("connect timed out"));
    }

    @Test
    @DisplayName("Spring Boot should apply the customizer to the autoconfigured RestClient.Builder")
    void shouldApplyCustomizerToAutoconfiguredBuilder() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RestClientAutoConfiguration.class))
                .withUserConfiguration(RestClientTimeoutConfig.class)
                .run(context -> assertFailsFast(context.getBean(RestClient.Builder.class),
                        new SocketTimeoutException("Read timed out")));
    }

    @Test
    @DisplayName("The timeout message should name the endpoint path, not a query that may carry credentials")
    void shouldKeepQueryOutOfTimeoutMessage() {
        AiServiceException thrown = assertInstanceOf(AiServiceException.class, postFailingWith(builder,
                "http://localhost/never-reached/api/chat?api_key=not-for-logs",
                new SocketTimeoutException("Read timed out")));

        assertTrue(thrown.getMessage().contains("/never-reached/api/chat"), "message was: " + thrown.getMessage());
        assertFalse(thrown.getMessage().contains("not-for-logs"), "message was: " + thrown.getMessage());
    }

    @Test
    @DisplayName("Non-timeout I/O errors should keep Spring AI's default retry behaviour")
    void shouldStillRetryNonTimeoutIoErrors() {
        AtomicInteger attempts = new AtomicInteger();
        RestClient client = builder.requestInterceptor((request, body, execution) -> {
            attempts.incrementAndGet();
            throw new IOException("connection reset");
        }).build();

        assertThrows(ResourceAccessException.class,
                () -> springAiRetryTemplate().execute(ctx -> post(client, "http://localhost/never-reached")));
        assertTrue(attempts.get() > 1, "transient I/O errors must still be retried, attempts=" + attempts.get());
    }

    @Test
    @DisplayName("A real read timeout should surface once, at the timeout, instead of being retried")
    void shouldFailFastOnRealReadTimeout() throws IOException {
        RuntimeException thrown = postOnceWithin("/slow", exchange -> {
            sleepQuietly(SERVER_DELAY);
            exchange.sendResponseHeaders(200, 2);
            try (var out = exchange.getResponseBody()) {
                out.write("ok".getBytes(StandardCharsets.UTF_8));
            }
        }, CUT_OFF_LIMIT);

        assertInstanceOf(AiServiceException.class, thrown);
    }

    @Test
    @DisplayName("The read timeout should also cut off a body that stalls after the headers, without a retry")
    void shouldCutOffStalledBodyAtReadTimeout() throws IOException {
        RuntimeException thrown = postOnceWithin("/stall", exchange -> {
            exchange.sendResponseHeaders(200, 10);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write("ab".getBytes(StandardCharsets.UTF_8));
                body.flush();
                sleepQuietly(BODY_STALL);
            }
        }, BODY_CUT_OFF_LIMIT);

        // Distinguishes this from the /slow case: a timeout before the headers arrive is
        // translated to AiServiceException by the interceptor. This one hits after the
        // interceptor returned, so it is not translated, but it is not retried either.
        assertFalse(thrown instanceof AiServiceException,
                "expected a timeout in the body phase, after the interceptor returned, got " + thrown);
        assertTrue(thrown.getCause() instanceof SocketTimeoutException,
                "expected an exception caused by SocketTimeoutException, got " + thrown
                        + " caused by " + thrown.getCause());
    }

    /** A timeout raised inside the builder's interceptor stack must surface as AiServiceException on the first attempt. */
    private static void assertFailsFast(RestClient.Builder builder, IOException timeout) {
        assertInstanceOf(AiServiceException.class,
                postFailingWith(builder, "http://localhost/never-reached", timeout));
    }

    /** Posts to the uri behind an interceptor that raises the given failure on every attempt; asserts a single attempt. */
    private static RuntimeException postFailingWith(RestClient.Builder builder, String uri, IOException failure) {
        AtomicInteger attempts = new AtomicInteger();
        RestClient client = builder.requestInterceptor((request, body, execution) -> {
            attempts.incrementAndGet();
            throw failure;
        }).build();

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> springAiRetryTemplate().execute(ctx -> post(client, uri)));
        assertEquals(1, attempts.get(), "must not be retried");
        return thrown;
    }

    /**
     * Serves the handler on a random port and posts to it through Spring AI's retry template, behind a
     * read timeout the test can wait for. Asserts a single attempt cut off within the limit, and returns
     * what was thrown.
     */
    private RuntimeException postOnceWithin(String path, HttpHandler handler, Duration cutOffLimit)
            throws IOException {
        ExecutorService handlerThreads = Executors.newSingleThreadExecutor();
        HttpServer server = startServer(handlerThreads, path, handler);
        try {
            AtomicInteger attempts = new AtomicInteger();
            RestClient client = builder.requestFactory(shortReadTimeoutFactory()).requestInterceptor((request, body, execution) -> {
                attempts.incrementAndGet();
                return execution.execute(request, body);
            }).build();

            long start = System.nanoTime();
            RuntimeException thrown = assertThrows(RuntimeException.class,
                    () -> springAiRetryTemplate().execute(
                            ctx -> post(client, "http://127.0.0.1:" + server.getAddress().getPort() + path)));
            Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

            assertEquals(1, attempts.get(), "must not be retried");
            assertTrue(elapsed.compareTo(cutOffLimit) < 0, "should be cut off by the read timeout, took " + elapsed);
            return thrown;
        } finally {
            server.stop(0);
            handlerThreads.shutdownNow();
        }
    }

    /** The handler runs on its own thread, so stop() does not wait for a handler left sleeping. */
    private static HttpServer startServer(ExecutorService handlerThreads, String path, HttpHandler handler)
            throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(handlerThreads);
        server.createContext(path, handler);
        server.start();
        return server;
    }

    /** Boot's transport, the one the customizer keeps, only with a read timeout the test can wait for. */
    private static ClientHttpRequestFactory shortReadTimeoutFactory() {
        return ClientHttpRequestFactories.get(
                ClientHttpRequestFactorySettings.DEFAULTS.withReadTimeout(SHORT_READ_TIMEOUT));
    }

    private static ClientHttpRequestFactory requestFactory(ApplicationContext context) {
        return (ClientHttpRequestFactory) ReflectionTestUtils.getField(
                context.getBean(RestClient.Builder.class), "requestFactory");
    }

    private static String post(RestClient client, String uri) {
        return client.post().uri(uri).retrieve().body(String.class);
    }

    /** Spring AI's production retry rules, only with the backoff delays shortened. */
    private static RetryTemplate springAiRetryTemplate() {
        SpringAiRetryProperties properties = new SpringAiRetryProperties();
        properties.getBackoff().setInitialInterval(MINIMAL_INITIAL_BACKOFF);
        properties.getBackoff().setMaxInterval(MINIMAL_MAX_BACKOFF);
        return new SpringAiRetryAutoConfiguration().retryTemplate(properties);
    }

    private static void sleepQuietly(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
