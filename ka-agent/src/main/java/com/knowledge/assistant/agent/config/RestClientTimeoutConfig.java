package com.knowledge.assistant.agent.config;

import com.knowledge.assistant.common.exception.AiServiceException;
import org.springframework.boot.web.client.ClientHttpRequestFactories;
import org.springframework.boot.web.client.ClientHttpRequestFactorySettings;
import org.springframework.boot.web.client.RestClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.SocketTimeoutException;
import java.time.Duration;

/**
 * Global guardrail for all autoconfigured RestClient-based clients (Spring AI zhipuai /
 * ollama): a hung TCP connection or a stalled LLM stream must fail at the read timeout
 * instead of holding the calling thread forever; a body that stalls midway takes a few
 * read timeouts at most, see below.
 *
 * <p>Budget: local Ollama 27B generation takes ~3 minutes on this machine, so the read
 * timeout is 5 minutes with headroom — it guards against true hangs, not slow responses.
 *
 * <p>Fail fast: Spring AI's default RetryTemplate retries ResourceAccessException, so a
 * read timeout would otherwise be re-sent 10 times (about 69 minutes in total). The
 * interceptor turns a timeout into AiServiceException, which that template does not
 * retry; other transient I/O errors keep Spring AI's default retry behaviour.
 *
 * <p>The factory stays the one Boot resolves for this classpath, HttpURLConnection today:
 * unlike the JDK HttpClient, its read timeout also cuts off a body that stalls midway.
 * Such a timeout hits after the interceptor returned and surfaces as RestClientException,
 * which Spring AI's template does not retry either, but only once the stalled response
 * has been drained, at the cost of one or two more read timeouts. The exception type
 * caught below is specific to this transport: re-verify it should another HTTP client
 * ever land on the classpath.
 *
 * <p>Scope note: only clients built from the autoconfigured RestClient.Builder are
 * affected, i.e. blocking calls; streaming responses go through WebClient.Builder and
 * are not covered by this guardrail. TeiEmbeddingModel and RerankClient build their own
 * request factories with explicit timeouts (60s / 10s) and keep those values.
 */
@Configuration
public class RestClientTimeoutConfig {

    @Bean
    public RestClientCustomizer restClientTimeoutCustomizer() {
        return builder -> builder
                .requestFactory(ClientHttpRequestFactories.get(
                        ClientHttpRequestFactorySettings.DEFAULTS
                                .withConnectTimeout(Duration.ofSeconds(10))
                                .withReadTimeout(Duration.ofMinutes(5))))
                .requestInterceptor((request, body, execution) -> {
                    try {
                        return execution.execute(request, body);
                    } catch (SocketTimeoutException ex) {
                        // Path only: the message is logged and returned to callers, and a query may carry credentials.
                        throw new AiServiceException("LLM request timed out: " + request.getMethod() + " "
                                + request.getURI().getPath(), ex);
                    }
                });
    }
}
