package webapp;

import java.io.*;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Dependency-free HTTP/1.1 + WebSocket server with routes, path params, static files and Apache-style access logs.
 * <pre>new WebServer().get("/hi/:name", (req, res) -> res.send("Hi " + req.param("name"))).start(8080);</pre>
 */
public final class WebServer {
    @FunctionalInterface
    public interface Handler { void handle(Request req, Response res) throws Exception; }

    /** Throw from a handler (or internally) to answer with a status code and message. */
    public static class HttpError extends RuntimeException {
        public final int status;
        public HttpError(int status, String message) { super(message); this.status = status; }
    }

    private record Route(String method, String[] parts, Handler handler, WebSocket.Handler ws) {}

    private static final int MAX_LINE = 8192, MAX_HEADERS = 100, MAX_BODY = 10 * 1024 * 1024;
    private static final DateTimeFormatter LOG_TIME = DateTimeFormatter.ofPattern("dd/MMM/yyyy:HH:mm:ss Z", Locale.ENGLISH);
    private static final Map<Integer, String> REASONS = Map.ofEntries(
        Map.entry(200, "OK"), Map.entry(201, "Created"), Map.entry(204, "No Content"), Map.entry(301, "Moved Permanently"),
        Map.entry(302, "Found"), Map.entry(304, "Not Modified"), Map.entry(400, "Bad Request"), Map.entry(401, "Unauthorized"),
        Map.entry(403, "Forbidden"), Map.entry(404, "Not Found"), Map.entry(405, "Method Not Allowed"),
        Map.entry(413, "Payload Too Large"), Map.entry(431, "Request Header Fields Too Large"),
        Map.entry(500, "Internal Server Error"), Map.entry(503, "Service Unavailable"));

    private final List<Route> routes = new CopyOnWriteArrayList<>();
    private final List<Path> staticDirs = new CopyOnWriteArrayList<>();
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "webserver-worker"); t.setDaemon(true); return t; });
    private volatile Consumer<String> logger = System.out::println;
    private volatile ServerSocket server;

    public WebServer get(String path, Handler h) { return route("GET", path, h); }
    public WebServer post(String path, Handler h) { return route("POST", path, h); }
    public WebServer put(String path, Handler h) { return route("PUT", path, h); }
    public WebServer patch(String path, Handler h) { return route("PATCH", path, h); }
    public WebServer delete(String path, Handler h) { return route("DELETE", path, h); }
    public WebServer any(String path, Handler h) { return route("*", path, h); }

    /** Registers a route. Path segments may be {@code :name} params or a trailing {@code *}. */
    public WebServer route(String method, String path, Handler h) { routes.add(new Route(method.toUpperCase(Locale.ROOT), split(path), h, null)); return this; }

    /** Registers a WebSocket endpoint. */
    public WebServer ws(String path, WebSocket.Handler h) { routes.add(new Route("GET", split(path), null, h)); return this; }

    /** Registers a WebSocket endpoint that only handles text messages. */
    public WebServer ws(String path, BiConsumer<WebSocket, String> onMessage) {
        return ws(path, new WebSocket.Handler() { @Override public void onMessage(WebSocket ws, String text) { onMessage.accept(ws, text); } });
    }

    /** Serves files from a folder for GET/HEAD requests no route matched; a directory (e.g. "/") serves its index.html. */
    public WebServer staticFiles(String dir) { staticDirs.add(Path.of(dir).toAbsolutePath().normalize()); return this; }

    /** Sets the access-log sink (default System.out). Lines use Apache combined log format. */
    public WebServer logger(Consumer<String> logger) { this.logger = logger == null ? s -> {} : logger; return this; }

    /** Listens on all network interfaces (0.0.0.0), reachable from other machines. */
    public WebServer start(int port) throws IOException { return start("0.0.0.0", port); }

    /**
     * Listens on one address: "127.0.0.1" or "localhost" = this machine only,
     * "0.0.0.0" = all interfaces (reachable from the network), or a specific IP of this machine.
     */
    public WebServer start(String host, int port) throws IOException {
        InetAddress addr = InetAddress.getByName(host);
        server = new ServerSocket(port, 50, addr);
        Thread t = new Thread(this::acceptLoop, "webserver-accept");
        t.start();
        String shown = addr.isAnyLocalAddress() ? "localhost" : addr instanceof Inet6Address ? "[" + addr.getHostAddress() + "]" : addr.getHostAddress();
        logger.accept("WebServer ready on http://" + shown + ":" + port() + (addr.isAnyLocalAddress() ? " (all interfaces)" : ""));
        return this;
    }

    public int port() { return server.getLocalPort(); }

    public void stop() {
        try { if (server != null) server.close(); } catch (IOException ignored) {}
        pool.shutdownNow();
    }

    private void acceptLoop() {
        ServerSocket ss = server;
        while (!ss.isClosed()) {
            try {
                Socket s = ss.accept();
                try { pool.execute(() -> serve(s)); } catch (RejectedExecutionException e) { s.close(); }
            } catch (IOException e) {
                if (!ss.isClosed()) e.printStackTrace();
            }
        }
    }

    private void serve(Socket s) {
        String ip = s.getInetAddress().getHostAddress();
        try (s) {
            s.setSoTimeout(30_000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = new BufferedOutputStream(s.getOutputStream());
            while (true) {
                String line = readLine(in);
                if (line == null) return;
                if (line.isEmpty()) continue;
                ZonedDateTime time = ZonedDateTime.now();
                Request req = null;
                Response res = new Response();
                boolean keepAlive = false;
                try {
                    String[] rl = line.split(" ");
                    if (rl.length != 3 || !rl[2].startsWith("HTTP/") || !rl[1].startsWith("/") && !rl[1].equals("*")) throw new HttpError(400, "Bad Request");
                    Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                    for (int n = 0; ; n++) {
                        String h = readLine(in);
                        if (h == null) return;
                        if (h.isEmpty()) break;
                        int c = h.indexOf(':');
                        if (c <= 0 || n >= MAX_HEADERS) throw new HttpError(c <= 0 ? 400 : 431, c <= 0 ? "Bad Request" : "Too Many Headers");
                        headers.merge(h.substring(0, c).trim(), h.substring(c + 1).trim(), (a, b) -> a + ", " + b);
                    }
                    byte[] body;
                    if (headers.getOrDefault("Transfer-Encoding", "").toLowerCase(Locale.ROOT).contains("chunked")) body = readChunked(in);
                    else {
                        long len = Long.parseLong(headers.getOrDefault("Content-Length", "0").trim());
                        if (len < 0) throw new HttpError(400, "Bad Content-Length");
                        if (len > MAX_BODY) throw new HttpError(413, "Payload Too Large");
                        body = readN(in, (int) len);
                    }
                    req = new Request(rl[0].toUpperCase(Locale.ROOT), rl[1], rl[2], headers, body, ip);
                    String conn = headers.getOrDefault("Connection", "").toLowerCase(Locale.ROOT);
                    keepAlive = req.version.equals("HTTP/1.1") ? !conn.contains("close") : conn.contains("keep-alive");

                    if ("websocket".equalsIgnoreCase(headers.get("Upgrade"))) {
                        Route r = match(req, true);
                        if (r != null) { upgrade(s, in, out, req, r.ws, time); return; }
                    }
                    Route r = match(req, false);
                    if (r != null) r.handler.handle(req, res);
                    else if (!serveStatic(req, res)) throw new HttpError(404, "Not Found");
                } catch (HttpError e) {
                    res = new Response().status(e.status).send(e.getMessage() == null ? "" : e.getMessage());
                    if (req == null) keepAlive = false;
                } catch (IllegalArgumentException e) {
                    res = new Response().status(400).send("Bad Request");
                    if (req == null) keepAlive = false;
                } catch (IOException e) {
                    if (req == null) throw e;
                    e.printStackTrace();
                    res = new Response().status(500).send("Internal Server Error");
                } catch (Exception e) {
                    e.printStackTrace();
                    res = new Response().status(500).send("Internal Server Error");
                }
                write(out, req, res, keepAlive);
                log(ip, time, line, res.status, req != null && req.method.equals("HEAD") ? 0 : res.body.length, req);
                if (!keepAlive) return;
            }
        } catch (SocketException | EOFException | java.net.SocketTimeoutException | HttpError ignored) {
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    private Route match(Request req, boolean ws) {
        String[] p = split(req.path);
        for (Route r : routes) {
            if ((r.ws != null) != ws) continue;
            if (!ws && !r.method.equals("*") && !r.method.equals(req.method) && !(req.method.equals("HEAD") && r.method.equals("GET"))) continue;
            Map<String, String> got = new LinkedHashMap<>();
            if (matches(r.parts, p, got)) { req.params.putAll(got); return r; }
        }
        return null;
    }

    private static boolean matches(String[] route, String[] path, Map<String, String> got) {
        for (int i = 0; i < route.length; i++) {
            if (route[i].equals("*") && i == route.length - 1) {
                got.put("*", decode(String.join("/", Arrays.copyOfRange(path, Math.min(i, path.length), path.length))));
                return true;
            }
            if (i >= path.length) return false;
            if (route[i].startsWith(":")) got.put(route[i].substring(1), decode(path[i]));
            else if (!route[i].equals(path[i])) return false;
        }
        return route.length == path.length;
    }

    private boolean serveStatic(Request req, Response res) {
        if (!req.method.equals("GET") && !req.method.equals("HEAD")) return false;
        String rel = decode(req.path);
        if (rel.indexOf('\0') >= 0) return false;
        for (Path root : staticDirs) {
            Path f = root.resolve(rel.replaceFirst("^/+", "")).normalize();
            if (!f.startsWith(root)) continue;
            if (Files.isDirectory(f)) {
                if (!req.path.endsWith("/")) { res.redirect(req.path + "/" + (req.queryString.isEmpty() ? "" : "?" + req.queryString)); return true; }
                f = f.resolve("index.html");
            }
            if (Files.isRegularFile(f)) { res.file(f); return true; }
        }
        return false;
    }

    private void upgrade(Socket s, InputStream in, OutputStream out, Request req, WebSocket.Handler h, ZonedDateTime time) throws Exception {
        String key = req.header("Sec-WebSocket-Key");
        if (key == null) throw new HttpError(400, "Missing Sec-WebSocket-Key");
        String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
            .digest((key.trim() + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.ISO_8859_1)));
        out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        log(req.ip, time, req.method + " " + req.target + " " + req.version, 101, 0, req);
        s.setSoTimeout(0);
        new WebSocket(s, out, req).run(h, in);
    }

    private static void write(OutputStream out, Request req, Response res, boolean keepAlive) throws IOException {
        boolean noBody = res.status < 200 || res.status == 204 || res.status == 304;
        StringBuilder sb = new StringBuilder("HTTP/1.1 ").append(res.status).append(' ').append(REASONS.getOrDefault(res.status, "")).append("\r\n");
        res.headers.putIfAbsent("Date", DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(java.time.ZoneOffset.UTC)));
        if (!noBody) {
            res.headers.put("Content-Length", String.valueOf(res.body.length));
            if (res.body.length > 0) res.headers.putIfAbsent("Content-Type", "application/octet-stream");
        } else res.headers.remove("Content-Length");
        res.headers.put("Connection", keepAlive ? "keep-alive" : "close");
        res.headers.forEach((k, v) -> sb.append(k).append(": ").append(v).append("\r\n"));
        out.write(sb.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1));
        if (!noBody && (req == null || !req.method.equals("HEAD"))) out.write(res.body);
        out.flush();
    }

    private void log(String ip, ZonedDateTime time, String requestLine, int status, int bytes, Request req) {
        String ref = req == null ? null : req.header("Referer"), ua = req == null ? null : req.header("User-Agent");
        logger.accept(ip + " - - [" + LOG_TIME.format(time) + "] \"" + esc(requestLine) + "\" " + status + " " + (bytes == 0 ? "-" : bytes)
            + " \"" + (ref == null ? "-" : esc(ref)) + "\" \"" + (ua == null ? "-" : esc(ua)) + "\"");
    }

    private static String esc(String s) { return s.replace("\\", "\\\\").replace("\"", "\\\""); }

    private static String[] split(String path) { return Arrays.stream(path.split("/")).filter(x -> !x.isEmpty()).toArray(String[]::new); }

    /** Percent-decodes a path segment ('+' stays '+'). */
    private static String decode(String s) { return URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8); }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != '\n') {
            if (c < 0) return null;
            if (b.size() >= MAX_LINE) throw new HttpError(431, "Line Too Long");
            b.write(c);
        }
        byte[] a = b.toByteArray();
        int n = a.length > 0 && a[a.length - 1] == '\r' ? a.length - 1 : a.length;
        return new String(a, 0, n, StandardCharsets.ISO_8859_1);
    }

    private static byte[] readN(InputStream in, int n) throws IOException {
        byte[] b = in.readNBytes(n);
        if (b.length < n) throw new EOFException();
        return b;
    }

    private static byte[] readChunked(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        while (true) {
            String l = readLine(in);
            if (l == null) throw new EOFException();
            int semi = l.indexOf(';');
            int n = Integer.parseInt((semi < 0 ? l : l.substring(0, semi)).trim(), 16);
            if (n < 0) throw new HttpError(400, "Bad Chunk");
            if (n == 0) {
                String t;
                do { t = readLine(in); } while (t != null && !t.isEmpty());
                return b.toByteArray();
            }
            if (b.size() + (long) n > MAX_BODY) throw new HttpError(413, "Payload Too Large");
            b.write(readN(in, n));
            readLine(in);
        }
    }
}
