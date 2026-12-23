package webapp;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class ServerTest {
    final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    final List<String> log = new CopyOnWriteArrayList<>();
    WebServer server;
    String base;

    WebServer start(Consumer<WebServer> config) throws IOException {
        server = new WebServer().logger(log::add);
        config.accept(server);
        server.start("127.0.0.1", 0);
        base = "http://127.0.0.1:" + server.port();
        return server;
    }

    @AfterEach void stop() { if (server != null) server.stop(); }

    HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path));
        if (headers.length > 0) b.headers(headers);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> post(String path, String contentType, String body) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", contentType)
            .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Sends raw bytes and returns everything the server answers until it closes the connection. */
    String raw(String request) throws IOException {
        try (Socket s = new Socket("127.0.0.1", server.port())) {
            s.setSoTimeout(5000);
            s.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            return new String(s.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    // ---------- routing basics ----------

    @Test void routesParamsAndQuery() throws Exception {
        start(s -> s.get("/users/:id", (q, r) -> r.json(Map.of("id", q.param("id"), "tags", q.queryAll("tag"), "last", q.query("tag"))))
                    .any("/files/*", (q, r) -> r.send(q.param("*"))));
        assertEquals("{\"id\":\"42 x\",\"tags\":[\"a\",\"b\"],\"last\":\"b\"}".length(), get("/users/42%20x?tag=a&tag=b").body().length());
        assertTrue(get("/users/42%20x?tag=a&tag=b").body().contains("\"tags\":[\"a\",\"b\"]"));
        assertEquals("a/b.txt", get("/files/a/b.txt").body());
        assertEquals(404, get("/nope").statusCode());
        assertTrue(log.stream().anyMatch(l -> l.matches("127\\.0\\.0\\.1 - - \\[.+] \"GET /nope HTTP/1\\.1\" 404 9 \"-\" \".+\"")), log.toString());
    }

    @Test void readyMessage() throws Exception {
        start(s -> {});
        assertEquals("WebServer ready on http://127.0.0.1:" + server.port(), log.get(0));
    }

    @Test void toMapMergesQueryJsonAndParams() throws Exception {
        start(s -> s.post("/m/:id", (q, r) -> r.json(q.toMap())));
        assertEquals("{\"x\":\"1\",\"y\":2,\"id\":\"7\"}", post("/m/7?x=1", "application/json", "{\"y\":2}").body());
    }

    // ---------- 1. header injection ----------

    @Test void headerInjectionIsBlocked() throws Exception {
        start(s -> s.get("/h", (q, r) -> r.header("X-Name", q.query("n")).send("ok"))
                    .get("/redir", (q, r) -> r.redirect(q.query("to"))));
        HttpResponse<String> res = get("/h?n=x%0d%0aSet-Cookie:%20hacked=1");
        assertEquals(400, res.statusCode());
        assertTrue(res.headers().allValues("Set-Cookie").isEmpty());
        assertEquals(400, get("/redir?to=/x%0d%0aSet-Cookie:%20a=1").statusCode());
        assertEquals("ok", get("/h?n=fine").body());
    }

    // ---------- 2. handler bugs still answer 400 but are logged; client JSON errors are not ----------

    @Test void illegalArgumentInHandlerIsLogged() throws Exception {
        start(s -> s.get("/bug", (q, r) -> r.json(Map.of("a", 1, "a", 2)))
                    .post("/json", (q, r) -> r.json(q.json())));
        PrintStream oldErr = System.err;
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        System.setErr(new PrintStream(err, true));
        try {
            assertEquals(400, get("/bug").statusCode());
            assertTrue(err.toString().contains("IllegalArgumentException"), "stack trace must be logged");
            err.reset();
            HttpResponse<String> bad = post("/json", "application/json", "{broken");
            assertEquals(400, bad.statusCode());
            assertTrue(bad.body().contains("Invalid JSON"));
            assertEquals("", err.toString(), "client JSON errors should not spam stack traces");
        } finally { System.setErr(oldErr); }
    }

    @Test void otherExceptionsAre500() throws Exception {
        start(s -> s.get("/boom", (q, r) -> { throw new IllegalStateException("x"); })
                    .get("/so", (q, r) -> recurse(0))
                    .get("/err", (q, r) -> { throw new WebServer.HttpError(403, "nope"); }));
        PrintStream oldErr = System.err;
        System.setErr(new PrintStream(new ByteArrayOutputStream()));
        try {
            assertEquals(500, get("/boom").statusCode());
            assertEquals(500, get("/so").statusCode());
        } finally { System.setErr(oldErr); }
        HttpResponse<String> e = get("/err");
        assertEquals(403, e.statusCode());
        assertEquals("nope", e.body());
    }

    static int recurse(int n) { return recurse(n + 1) + 1; }

    // ---------- 3. deep JSON ----------

    @Test void deeplyNestedJsonGets400() throws Exception {
        start(s -> s.post("/json", (q, r) -> r.json(q.json())));
        assertEquals(400, post("/json", "application/json", "[".repeat(200_000)).statusCode());
    }

    // ---------- 4. Expect: 100-continue ----------

    @Test void expectContinueIsAnswered() throws Exception {
        start(s -> s.post("/echo", (q, r) -> r.send("got " + q.bodyBytes().length)));
        try (Socket so = new Socket("127.0.0.1", server.port())) {
            so.setSoTimeout(2000);
            OutputStream out = so.getOutputStream();
            out.write("POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\nExpect: 100-continue\r\nConnection: close\r\n\r\n".getBytes());
            out.flush();
            BufferedReader in = new BufferedReader(new InputStreamReader(so.getInputStream()));
            assertEquals("HTTP/1.1 100 Continue", in.readLine()); // must arrive BEFORE we send the body
            assertEquals("", in.readLine());
            out.write("hello".getBytes());
            out.flush();
            assertEquals("HTTP/1.1 200 OK", in.readLine());
        }
    }

    @Test void tooLargeBodyIsRejected() throws Exception {
        start(s -> s.maxBodySize(10).post("/echo", (q, r) -> r.send("x")));
        assertTrue(raw("POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: 11\r\nExpect: 100-continue\r\n\r\n").startsWith("HTTP/1.1 413"));
    }

    @Test void requestSmugglingHeadersAreRejected() throws Exception {
        start(s -> s.post("/echo", (q, r) -> r.send("x")));
        assertTrue(raw("POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: 3\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n").startsWith("HTTP/1.1 400"));
        assertTrue(raw("POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: gzip\r\nConnection: close\r\n\r\nabc").startsWith("HTTP/1.1 501"), "unsupported Transfer-Encoding is refused, not read as no body");
    }

    @Test void chunkedBody() throws Exception {
        start(s -> s.post("/echo", (q, r) -> r.send(q.body())));
        String res = raw("POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n3\r\nabc\r\n2;ext=1\r\nde\r\n0\r\n\r\n");
        assertTrue(res.startsWith("HTTP/1.1 200") && res.endsWith("abcde"), res);
    }

    // ---------- 6. slow clients and connection limit ----------

    @Test void slowClientIsDisconnected() throws Exception {
        start(s -> s.requestTimeout(300).get("/", (q, r) -> r.send("x")));
        try (Socket so = new Socket("127.0.0.1", server.port())) {
            so.setSoTimeout(3000);
            OutputStream out = so.getOutputStream();
            long t0 = System.nanoTime();
            boolean closed = false;
            for (int i = 0; i < 40 && !closed; i++) { // trickle one byte every 100 ms: each read is "on time", the request is not
                try { out.write('G'); out.flush(); } catch (IOException e) { closed = true; }
                Thread.sleep(100);
            }
            if (!closed) closed = so.getInputStream().read() < 0;
            assertTrue(closed, "trickling client must be cut off");
            assertTrue(System.nanoTime() - t0 < 3_000_000_000L);
        }
    }

    @Test void connectionLimitAnswers503() throws Exception {
        start(s -> s.maxConnections(1).get("/", (q, r) -> r.send("x")));
        try (Socket first = new Socket("127.0.0.1", server.port())) {
            Thread.sleep(200); // let the server register the first connection
            assertTrue(raw("GET / HTTP/1.1\r\nHost: x\r\n\r\n").startsWith("HTTP/1.1 503"));
        }
        Thread.sleep(200);
        assertEquals(200, get("/").statusCode());
    }

    // ---------- 7. stop() closes open connections ----------

    @Test void stopClosesWebSockets() throws Exception {
        CountDownLatch closed = new CountDownLatch(1);
        start(s -> s.ws("/ws", new WebSocket.Handler() { @Override public void onClose(WebSocket ws, int code, String reason) { closed.countDown(); } }));
        client.newWebSocketBuilder().buildAsync(URI.create("ws://127.0.0.1:" + server.port() + "/ws"), new java.net.http.WebSocket.Listener() {}).get(5, TimeUnit.SECONDS);
        server.stop();
        assertTrue(closed.await(3, TimeUnit.SECONDS));
    }

    // ---------- 8. dead WebSockets are detected ----------

    @Test void deadWebSocketIsClosedAfterUnansweredPing() throws Exception {
        CountDownLatch closed = new CountDownLatch(1);
        start(s -> s.wsPingInterval(200).ws("/ws", new WebSocket.Handler() { @Override public void onClose(WebSocket ws, int c, String r) { closed.countDown(); } }));
        try (Socket so = new Socket("127.0.0.1", server.port())) { // handshake, then never answer anything
            so.getOutputStream().write(wsHandshake(null).getBytes());
            assertTrue(closed.await(3, TimeUnit.SECONDS), "server must give up on a peer that ignores pings");
        }
    }

    @Test void liveWebSocketSurvivesPings() throws Exception {
        start(s -> s.wsPingInterval(100).ws("/ws", (ws, m) -> ws.send("echo:" + m)));
        CompletableFuture<String> got = new CompletableFuture<>();
        java.net.http.WebSocket w = client.newWebSocketBuilder().buildAsync(URI.create("ws://127.0.0.1:" + server.port() + "/ws"),
            new java.net.http.WebSocket.Listener() {
                final StringBuilder sb = new StringBuilder();
                @Override public CompletionStage<?> onText(java.net.http.WebSocket ws, CharSequence d, boolean last) {
                    sb.append(d); if (last) got.complete(sb.toString()); ws.request(1); return null;
                }
            }).get(5, TimeUnit.SECONDS);
        Thread.sleep(600); // several ping rounds; the Java client answers pings automatically
        w.sendText("x".repeat(70_000), true);
        assertEquals("echo:" + "x".repeat(70_000), got.get(5, TimeUnit.SECONDS));
    }

    // ---------- 10. WebSocket origin check ----------

    String wsHandshake(String origin) {
        return "GET /ws HTTP/1.1\r\nHost: 127.0.0.1:" + server.port() + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
            + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n" + (origin == null ? "" : "Origin: " + origin + "\r\n") + "\r\n";
    }

    String wsStatus(String origin) throws IOException {
        try (Socket so = new Socket("127.0.0.1", server.port())) {
            so.setSoTimeout(2000);
            so.getOutputStream().write(wsHandshake(origin).getBytes());
            return new BufferedReader(new InputStreamReader(so.getInputStream())).readLine();
        }
    }

    @Test void websocketOriginCheck() throws Exception {
        start(s -> s.ws("/ws", (ws, m) -> {}));
        assertEquals("HTTP/1.1 101 Switching Protocols", wsStatus(null));                       // non-browser client
        assertEquals("HTTP/1.1 101 Switching Protocols", wsStatus("http://127.0.0.1:" + server.port())); // same origin
        assertEquals("HTTP/1.1 403 Forbidden", wsStatus("https://evil.example"));
        server.allowOrigins("https://evil.example/");
        assertEquals("HTTP/1.1 101 Switching Protocols", wsStatus("https://evil.example"));
        server.allowOrigins("*");
        assertEquals("HTTP/1.1 101 Switching Protocols", wsStatus("https://anything.example"));
    }

    // ---------- 11. cookies ----------

    @Test void multipleCookies() throws Exception {
        start(s -> s.get("/set", (q, r) -> r.cookie("a", "1").cookie("b", "2", "Path=/; Max-Age=60").send("ok"))
                    .get("/read", (q, r) -> r.json(q.cookies()))
                    .get("/bad", (q, r) -> r.cookie("a", "has space")));
        List<String> set = get("/set").headers().allValues("Set-Cookie");
        assertEquals(List.of("a=1; Path=/; HttpOnly; SameSite=Lax", "b=2; Path=/; Max-Age=60"), set);
        assertEquals("{\"a\":\"1\",\"b\":\"x y\"}", get("/read", "Cookie", "a=1; b=\"x y\"").body());
        assertEquals(400, get("/bad").statusCode());
    }

    // ---------- 12. file uploads ----------

    @Test void multipartUpload() throws Exception {
        start(s -> s.post("/up", (q, r) -> {
            UploadedFile f = q.file("doc");
            r.json(Map.of("title", q.form().get("title"), "name", f.fileName(), "type", f.contentType(),
                "content", new String(f.bytes(), StandardCharsets.UTF_8), "files", q.files().size(), "map", q.toMap().get("title")));
        }));
        String b = "----X7";
        String body = "--" + b + "\r\nContent-Disposition: form-data; name=\"title\"\r\n\r\nHällo\r\n"
            + "--" + b + "\r\nContent-Disposition: form-data; name=\"doc\"; filename=\"C:\\\\tmp\\\\a.txt\"\r\nContent-Type: text/plain\r\n\r\nline1\r\nline2\r\n"
            + "--" + b + "\r\nContent-Disposition: form-data; name=\"empty\"; filename=\"\"\r\n\r\n\r\n"
            + "--" + b + "--\r\n";
        HttpResponse<String> res = post("/up", "multipart/form-data; boundary=" + b, body);
        assertEquals(200, res.statusCode(), res.body());
        Map<String, Object> m = Json.parseObject(res.body());
        assertEquals("Hällo", m.get("title"));
        assertEquals("a.txt", m.get("name"));
        assertEquals("text/plain", m.get("type"));
        assertEquals("line1\r\nline2", m.get("content"));
        assertEquals(1L, m.get("files"));
        assertEquals("Hällo", m.get("map"));
    }

    @Test void urlencodedForm() throws Exception {
        start(s -> s.post("/f", (q, r) -> r.json(q.form())));
        assertEquals("{\"a\":\"1\",\"b\":\"hello world\"}", post("/f", "application/x-www-form-urlencoded", "a=1&b=hello+world").body());
    }

    // ---------- 14. static files: caching, ranges, streaming, traversal ----------

    @Test void staticFiles(@TempDir Path dir) throws Exception {
        Path pub = Files.createDirectories(dir.resolve("public"));
        Files.writeString(pub.resolve("index.html"), "<h1>home</h1>");
        Files.writeString(pub.resolve("data.txt"), "0123456789");
        Files.createDirectories(pub.resolve("sub"));
        Files.writeString(pub.resolve("sub/index.html"), "sub");
        Files.writeString(dir.resolve("secret.txt"), "SECRET");
        start(s -> s.staticFiles(pub.toString()).get("/page", (q, r) -> r.file(pub.resolve("index.html"))));

        HttpResponse<String> home = get("/");
        assertEquals("<h1>home</h1>", home.body());
        assertEquals("text/html; charset=utf-8", home.headers().firstValue("Content-Type").orElse(""));
        String etag = home.headers().firstValue("ETag").orElseThrow();
        assertEquals(304, get("/", "If-None-Match", etag).statusCode());
        assertEquals(304, get("/page", "If-None-Match", etag).statusCode()); // res.file() in routes too
        assertEquals(304, get("/", "If-Modified-Since", home.headers().firstValue("Last-Modified").orElseThrow()).statusCode());
        assertEquals(200, get("/", "If-None-Match", "\"other\"").statusCode());

        HttpResponse<String> part = get("/data.txt", "Range", "bytes=2-4");
        assertEquals(206, part.statusCode());
        assertEquals("234", part.body());
        assertEquals("bytes 2-4/10", part.headers().firstValue("Content-Range").orElse(""));
        assertEquals("789", get("/data.txt", "Range", "bytes=-3").body());
        assertEquals("89", get("/data.txt", "Range", "bytes=8-").body());
        assertEquals(416, get("/data.txt", "Range", "bytes=50-").statusCode());
        assertEquals("0123456789", get("/data.txt", "Range", "bytes=x").body()); // malformed: whole file

        assertEquals(302, get("/sub").statusCode());
        assertEquals("sub", get("/sub/").body());
        assertTrue(raw("GET /../secret.txt HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n").startsWith("HTTP/1.1 404"));
        assertTrue(raw("GET /%2e%2e/secret.txt HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n").startsWith("HTTP/1.1 404"));
        String head = raw("HEAD /data.txt HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
        assertTrue(head.contains("Content-Length: 10") && head.endsWith("\r\n\r\n"), head);
    }

    @Test void keepAlive() throws Exception {
        start(s -> s.get("/", (q, r) -> r.send("x")));
        String res = raw("GET / HTTP/1.1\r\nHost: x\r\n\r\nGET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
        assertEquals(2, res.split("HTTP/1.1 200 OK", -1).length - 1, res);
    }
}
