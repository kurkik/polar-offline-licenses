package io.github.kurkik.offlinelicenses;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;

/**
 * Sends the client's HTTP requests. The default, {@link #jdk()}, uses {@link HttpClient}; implement this to go
 * through your platform's HTTP stack instead (an IDE's proxy settings, for example).
 *
 * <p>Return every HTTP answer, including 4xx and 5xx, as a {@link Response}; throw {@link IOException} only when
 * there is no answer (no network, refused, timeout).
 */
@FunctionalInterface
public interface HttpTransport {

    /**
     * Sends one request.
     *
     * @param request the request
     * @return the answer, whatever its status
     * @throws IOException when no answer arrived in time
     */
    Response send(Request request) throws IOException;

    /**
     * An HTTP request.
     *
     * @param method {@code GET} or {@code POST}
     * @param uri the full URI
     * @param body a JSON body for {@code POST}, or {@code null}
     * @param timeout how long to wait for the whole answer
     */
    record Request(String method, URI uri, String body, Duration timeout) {
        /**
         * Checks the arguments.
         *
         * @param method the method
         * @param uri the URI
         * @param body the body, or {@code null}
         * @param timeout the timeout
         */
        public Request {
            Objects.requireNonNull(method, "method");
            Objects.requireNonNull(uri, "uri");
            Objects.requireNonNull(timeout, "timeout");
        }
    }

    /**
     * An HTTP answer.
     *
     * @param status the status code
     * @param body the body as text (empty if none)
     */
    record Response(int status, String body) {
        /**
         * Checks the arguments.
         *
         * @param status the status
         * @param body the body
         */
        public Response {
            Objects.requireNonNull(body, "body");
        }
    }

    /**
     * A transport on a new {@link HttpClient} with a 10-second connect timeout and the JVM's default proxy selector.
     *
     * @return the transport
     */
    static HttpTransport jdk() {
        return jdk(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
    }

    /**
     * A transport on your {@link HttpClient}, for your proxy, TLS or executor settings.
     *
     * @param client the client
     * @return the transport
     */
    static HttpTransport jdk(HttpClient client) {
        Objects.requireNonNull(client, "client");
        return request -> {
            HttpRequest.Builder b = HttpRequest.newBuilder(request.uri())
                    .timeout(request.timeout())
                    .header("Accept", "application/json")
                    .header("User-Agent", LeaseClient.USER_AGENT);
            if (request.body() != null) {
                b.header("Content-Type", "application/json")
                        .method(request.method(), HttpRequest.BodyPublishers.ofString(request.body(), StandardCharsets.UTF_8));
            } else {
                b.method(request.method(), HttpRequest.BodyPublishers.noBody());
            }
            try {
                HttpResponse<String> r = client.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                return new Response(r.statusCode(), r.body() == null ? "" : r.body());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                InterruptedIOException io = new InterruptedIOException("interrupted");
                io.initCause(e);
                throw io;
            }
        };
    }
}
