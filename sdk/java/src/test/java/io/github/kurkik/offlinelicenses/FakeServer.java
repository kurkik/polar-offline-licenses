package io.github.kurkik.offlinelicenses;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** A lease server on the JDK's HttpServer: each request gets the answer of the current {@link Handler}. */
final class FakeServer implements AutoCloseable {

    /** One recorded request. */
    record Seen(String method, String path, String body) {
    }

    /** An answer, or {@code null} to close the connection without one. */
    record Answer(int status, String body, long delayMillis) {
        static Answer of(int status, String body) {
            return new Answer(status, body, 0);
        }

        static Answer lease(String token) {
            return of(200, "{\"lease\":\"" + token + "\",\"expires_at\":\"2027-01-01T00:00:00Z\"}");
        }
    }

    @FunctionalInterface
    interface Handler {
        Answer answer(Seen request) throws Exception;
    }

    private final HttpServer server;
    final List<Seen> requests = new CopyOnWriteArrayList<>();
    final AtomicInteger count = new AtomicInteger();
    volatile Handler handler = r -> Answer.of(500, "{\"error\":\"internal\"}");

    FakeServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "fake-server");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/", this::handle);
        server.start();
    }

    FakeServer answer(Answer a) {
        handler = r -> a;
        return this;
    }

    URI url() {
        return URI.create("http://" + server.getAddress().getHostString() + ":" + server.getAddress().getPort());
    }

    private void handle(HttpExchange ex) throws IOException {
        try {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Seen seen = new Seen(ex.getRequestMethod(), ex.getRequestURI().getPath(), body);
            requests.add(seen);
            count.incrementAndGet();
            Answer a;
            try {
                a = handler.answer(seen);
            } catch (Exception e) {
                a = Answer.of(500, "{\"error\":\"" + e.getClass().getSimpleName() + "\"}");
            }
            if (a.delayMillis() > 0) {
                Thread.sleep(a.delayMillis());
            }
            byte[] bytes = a.body().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(a.status(), bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(bytes);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            // The client went away (timeout tests).
        } finally {
            ex.close();
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
