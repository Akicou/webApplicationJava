package webapp;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.net.Socket;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class MiddlewareTest {
    final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    final List<String> order = new CopyOnWriteArrayList<>();
    WebServer server;

    @AfterEach void stop() { if (server != null) server.stop(); }

    HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path));
        if (headers.length > 0) b.headers(headers);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test void orderBeforeAfterAndAttributes() throws Exception {
        server = new WebServer().logger(null)
            .use((req, res, next) -> { order.add("a-before"); next.run(); order.add("a-after"); })
            .use((req, res, next) -> { req.attr("user", "Ann"); order.add("b"); next.run(); })
            .get("/", (req, res) -> { order.add("handler"); res.send("hi " + req.<String>attr("user")); })
            .start("127.0.0.1", 0);
        assertEquals("hi Ann", get("/").body());
        assertEquals(List.of("a-before", "b", "handler", "a-after"), order);
    }

    @Test void shortCircuitAndPrefix() throws Exception {
        server = new WebServer().logger(null)
            .use("/admin", (req, res, next) -> {
                if (!"secret".equals(req.header("X-Token"))) { res.status(401).send("login first"); return; }
                next.run();
            })
            .get("/admin/panel", (req, res) -> res.send("panel"))
            .get("/administrator", (req, res) -> res.send("not under /admin"))
            .get("/public", (req, res) -> res.send("public"))
            .start("127.0.0.1", 0);
        HttpResponse<String> denied = get("/admin/panel");
        assertEquals(401, denied.statusCode());
        assertEquals("login first", denied.body());
        assertEquals("panel", get("/admin/panel", "X-Token", "secret").body());
        assertEquals("not under /admin", get("/administrator").body());
        assertEquals("public", get("/public").body());
    }

    @Test void runsForStaticFilesAnd404AndKeepsHeadersOnErrors(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("a.txt"), "file");
        server = new WebServer().logger(null).staticFiles(dir.toString())
            .use((req, res, next) -> { res.header("Access-Control-Allow-Origin", "*"); next.run(); })
            .get("/boom", (req, res) -> { res.type("application/json"); throw new WebServer.HttpError(409, "conflict"); })
            .start("127.0.0.1", 0);
        HttpResponse<String> f = get("/a.txt");
        assertEquals("file", f.body());
        assertEquals("*", f.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
        HttpResponse<String> nf = get("/missing");
        assertEquals(404, nf.statusCode());
        assertEquals("*", nf.headers().firstValue("Access-Control-Allow-Origin").orElse(""), "CORS header must survive errors");
        HttpResponse<String> err = get("/boom");
        assertEquals(409, err.statusCode());
        assertTrue(err.headers().firstValue("Content-Type").orElse("").startsWith("text/plain"), "handler's content type must not leak into the error");
    }

    @Test void middlewareCanCatchErrorsAndWrapResponses() throws Exception {
        server = new WebServer().logger(null)
            .use((req, res, next) -> {
                try { next.run(); }
                catch (IllegalStateException e) { res.status(503).json(Map.of("error", e.getMessage())); }
            })
            .get("/fail", (req, res) -> { throw new IllegalStateException("db down"); })
            .start("127.0.0.1", 0);
        HttpResponse<String> r = get("/fail");
        assertEquals(503, r.statusCode());
        assertEquals("{\"error\":\"db down\"}", r.body());
    }

    @Test void guardsWebSocketHandshakes() throws Exception {
        server = new WebServer().logger(null)
            .use("/ws", (req, res, next) -> { if (req.query("token") == null) { res.status(401).send("no token"); return; } next.run(); })
            .ws("/ws", (ws, m) -> ws.send(m))
            .start("127.0.0.1", 0);
        assertEquals("HTTP/1.1 401 Unauthorized", wsStatus("/ws"));
        assertEquals("HTTP/1.1 101 Switching Protocols", wsStatus("/ws?token=1"));
    }

    String wsStatus(String path) throws IOException {
        try (Socket so = new Socket("127.0.0.1", server.port())) {
            so.setSoTimeout(2000);
            so.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n").getBytes());
            return new BufferedReader(new InputStreamReader(so.getInputStream())).readLine();
        }
    }

    @Test void renderWithAttributesAndEscaping(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("layout.html"), "<h1>{% block title %}{% endblock %}</h1>\n{% if user %}<p>Hi {{ user.name }}</p>{% endif %}\n{% block body %}{% endblock %}");
        Files.writeString(dir.resolve("games.html"), """
            {% extends "layout.html" %}
            {% block title %}Games ({{ games | length }}){% endblock %}
            {% block body %}
            <ul>
              {% for g in games %}
              <li class="{{ loop.first ? 'x' : 'y' }}">{{ g.word }}</li>
              {% endfor %}
            </ul>
            <p>{{ request.path }}</p>
            {% endblock %}
            """.replace("{{ loop.first ? 'x' : 'y' }}", "{% if loop.first %}first{% endif %}"));
        record Player(String name) {}
        server = new WebServer().logger(null).templates(dir.toString())
            .use((req, res, next) -> { req.attr("user", new Player("<Ann>")); next.run(); })
            .get("/games", (req, res) -> res.render("games.html", Map.of("games", List.of(Map.of("word", "apple"), Map.of("word", "<script>")))))
            .get("/broken", (req, res) -> res.render("nope.html"))
            .start("127.0.0.1", 0);
        HttpResponse<String> r = get("/games");
        assertEquals(200, r.statusCode());
        assertEquals("text/html; charset=utf-8", r.headers().firstValue("Content-Type").orElse(""));
        assertEquals("<h1>Games (2)</h1>\n<p>Hi &lt;Ann&gt;</p>\n<ul>\n  <li class=\"first\">apple</li>\n  <li class=\"\">&lt;script&gt;</li>\n</ul>\n<p>/games</p>\n", r.body());
        PrintStream oldErr = System.err;
        System.setErr(new PrintStream(new ByteArrayOutputStream()));
        try { assertEquals(500, get("/broken").statusCode()); } finally { System.setErr(oldErr); }
    }
}
