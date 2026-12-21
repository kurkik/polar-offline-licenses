package io.github.kurkik.offlinelicenses;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kurkik.offlinelicenses.FakeServer.Answer;
import io.github.kurkik.offlinelicenses.internal.Json;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The client against a fake server: every kind of answer. */
class LeaseClientTest {
    final FakeServer server;
    final LeaseClient client;

    LeaseClientTest() throws IOException {
        server = new FakeServer();
        client = new LeaseClient(server.url(), HttpTransport.jdk(), Duration.ofSeconds(5));
    }

    @AfterEach
    void stop() {
        server.close();
    }

    @Test
    void issued() throws Exception {
        server.answer(Answer.lease("a.b.c"));
        LeaseResponse r = client.requestLease("  KURKIK-REVIEW-1\n", false);
        LeaseResponse.Issued issued = assertInstanceOf(LeaseResponse.Issued.class, r);
        assertEquals("a.b.c", issued.lease());
        assertEquals("2027-01-01T00:00:00Z", issued.expiresAt());
        FakeServer.Seen seen = server.requests.get(0);
        assertEquals("POST", seen.method());
        assertEquals("/v1/lease", seen.path());
        assertEquals(Map.of("key", "KURKIK-REVIEW-1", "offline", false), Json.parse(seen.body()));
    }

    @Test
    void offlineFlag() throws Exception {
        server.answer(Answer.lease("a.b.c"));
        client.requestLease("K-1", true);
        assertEquals(true, ((Map<?, ?>) Json.parse(server.requests.get(0).body())).get("offline"));
    }

    @Test
    void noAccess() {
        server.answer(Answer.of(403, "{\"error\":\"no_access\"}"));
        assertEquals(new LeaseResponse.NoAccess("no_access"), client.requestLease("K-1", false));
        server.answer(Answer.of(403, "not json"));
        assertEquals(new LeaseResponse.NoAccess("no_access"), client.requestLease("K-1", false));
    }

    @Test
    void rejected() {
        server.answer(Answer.of(400, "{\"error\":\"unknown_prefix\"}"));
        assertEquals(new LeaseResponse.Rejected("unknown_prefix"), client.requestLease("NOPE-1", false));
        server.answer(Answer.of(400, ""));
        assertEquals(new LeaseResponse.Rejected(null), client.requestLease("NOPE-1", false));
    }

    @Test
    void unavailable() {
        server.answer(Answer.of(429, "Rate limit exceeded"));
        assertEquals(new LeaseResponse.Unavailable(429, "HTTP 429"), client.requestLease("K-1", false));
        server.answer(Answer.of(500, "{\"error\":\"internal\"}"));
        assertEquals(new LeaseResponse.Unavailable(500, "internal"), client.requestLease("K-1", false));
        server.answer(Answer.of(502, "{\"error\":\"upstream\"}"));
        assertEquals(new LeaseResponse.Unavailable(502, "upstream"), client.requestLease("K-1", false));
        server.answer(Answer.of(404, "{\"error\":\"not_found\"}"));
        assertEquals(new LeaseResponse.Unavailable(404, "not_found"), client.requestLease("K-1", false));
    }

    @Test
    void okWithoutLease() {
        server.answer(Answer.of(200, "{\"expires_at\":\"x\"}"));
        assertEquals(new LeaseResponse.Unavailable(200, "200 without a lease"), client.requestLease("K-1", false));
        server.answer(Answer.of(200, "<html>"));
        assertEquals(new LeaseResponse.Unavailable(200, "200 without a lease"), client.requestLease("K-1", false));
    }

    @Test
    void timeout() {
        server.answer(new Answer(200, "{\"lease\":\"a.b.c\"}", 3000));
        long start = System.nanoTime();
        LeaseResponse r = client.requestLease("K-1", false, Duration.ofMillis(300));
        assertEquals(new LeaseResponse.Unavailable(0, "timeout"), r);
        assertTrue(System.nanoTime() - start < 2_000_000_000L);
    }

    @Test
    void refused() throws IOException {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        LeaseClient closed = new LeaseClient(URI.create("http://127.0.0.1:" + port), HttpTransport.jdk(), Duration.ofSeconds(2));
        LeaseResponse.Unavailable u = assertInstanceOf(LeaseResponse.Unavailable.class, closed.requestLease("K-1", false));
        assertEquals(0, u.status());
    }

    @Test
    void transportExceptionIsUnavailable() {
        LeaseClient broken = new LeaseClient(URI.create("https://example.invalid"), r -> {
            throw new IllegalStateException("boom");
        }, Duration.ofSeconds(1));
        assertEquals(new LeaseResponse.Unavailable(0, "IllegalStateException: boom"), broken.requestLease("K", false));
    }

    @Test
    void basePathIsKept() {
        LeaseClient prefixed = new LeaseClient(URI.create(server.url() + "/licensing/"), HttpTransport.jdk(),
                Duration.ofSeconds(5));
        server.answer(Answer.of(403, "{\"error\":\"no_access\"}"));
        prefixed.requestLease("K-1", false);
        assertEquals("/licensing/v1/lease", server.requests.get(0).path());
    }

    @Test
    void info() throws Exception {
        server.answer(Answer.of(200, "{\"env\":\"sandbox\",\"portal_url\":\"https://polar.sh/x/portal\","
                + "\"offline_prefixes\":[\"KURKIK-ALL\",\"KURKIK-REVIEW\"],"
                + "\"page\":{\"title\":\"T\",\"lede\":\"L\",\"file_name\":\"f\"},"
                + "\"products\":{\"review\":{\"name\":\"Kurkik Review\"},\"cli\":{\"name\":\"Kurkik CLI\"}}}"));
        Info info = client.info();
        assertEquals("sandbox", info.env());
        assertEquals("https://polar.sh/x/portal", info.portalUrl());
        assertEquals(List.of("KURKIK-ALL", "KURKIK-REVIEW"), info.offlinePrefixes());
        assertEquals(Map.of("review", "Kurkik Review", "cli", "Kurkik CLI"), info.productNames());
        assertEquals("T", ((Map<?, ?>) info.json().get("page")).get("title"));
        assertEquals("GET", server.requests.get(0).method());
        assertEquals("/v1/info", server.requests.get(0).path());

        server.answer(Answer.of(500, "{}"));
        assertThrows(IOException.class, client::info);
        server.answer(Answer.of(200, "[]"));
        assertThrows(IOException.class, client::info);
    }

    @Test
    void relativeUrlRefused() {
        assertThrows(IllegalArgumentException.class, () -> new LeaseClient(URI.create("/v1")));
    }
}
