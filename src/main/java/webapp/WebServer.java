package webapp;

import java.io.*;
import java.net.*;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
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

    /**
     * Runs before route handlers (and static files). Call {@code next.run()} to continue; code after it runs once
     * the handler has finished. Not calling next stops the request: send a response yourself (e.g. 401).
     */
    @FunctionalInterface
    public interface Middleware { void handle(Request req, Response res, Next next) throws Exception; }

    /** Continues with the next middleware, or the route handler. */
    @FunctionalInterface
    public interface Next { void run() throws Exception; }

    /** Throw from a handler (or internally) to answer with a status code and message. */
    public static class HttpError extends RuntimeException {
        public final int status;
        public HttpError(int status, String message) { super(message); this.status = status; }
    }

    private record Route(String method, String[] parts, Handler handler, WebSocket.Handler ws) {}
    private record Use(String prefix, Middleware middleware) {}

    private static final int MAX_LINE = 8192, MAX_HEADERS = 100;
    private static final DateTimeFormatter LOG_TIME = DateTimeFormatter.ofPattern("dd/MMM/yyyy:HH:mm:ss Z", Locale.ENGLISH);
    private static final Map<Integer, String> REASONS = Map.ofEntries(
        Map.entry(100, "Continue"), Map.entry(200, "OK"), Map.entry(201, "Created"), Map.entry(204, "No Content"),
        Map.entry(206, "Partial Content"), Map.entry(301, "Moved Permanently"), Map.entry(302, "Found"),
        Map.entry(303, "See Other"), Map.entry(304, "Not Modified"), Map.entry(307, "Temporary Redirect"),
        Map.entry(400, "Bad Request"), Map.entry(401, "Unauthorized"), Map.entry(403, "Forbidden"), Map.entry(404, "Not Found"),
        Map.entry(405, "Method Not Allowed"), Map.entry(409, "Conflict"), Map.entry(413, "Payload Too Large"),
        Map.entry(416, "Range Not Satisfiable"), Map.entry(422, "Unprocessable Content"), Map.entry(429, "Too Many Requests"),
        Map.entry(431, "Request Header Fields Too Large"), Map.entry(500, "Internal Server Error"), Map.entry(501, "Not Implemented"), Map.entry(503, "Service Unavailable"));

    private final List<Route> routes = new CopyOnWriteArrayList<>();
    private final List<Use> middleware = new CopyOnWriteArrayList<>();
    private volatile Templates templates = new Templates(".");
    private final List<Path> staticDirs = new CopyOnWriteArrayList<>();
    private final Set<Socket> openSockets = ConcurrentHashMap.newKeySet();
    private final ExecutorService pool = newPool();
    private volatile Consumer<String> logger = System.out::println;
    private volatile ServerSocket server;
    private volatile Set<String> allowedOrigins = Set.of(); // empty = same origin only
    private volatile int maxConnections = 10_000, requestTimeoutMs = 30_000, wsPingIntervalMs = 30_000;
    private volatile long maxBodySize = 10L * 1024 * 1024;
    private volatile boolean renderStaticJs;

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

    /**
     * Adds a middleware for every request (HTTP routes, static files, 404s and WebSocket handshakes), in the order added.
     * Example: {@code server.use((req, res, next) -> { long t = System.nanoTime(); next.run(); System.out.println(System.nanoTime() - t); });}
     */
    public WebServer use(Middleware m) { return use("/", m); }

    /** Adds a middleware for paths under a prefix: "/admin" matches /admin and /admin/..., not /administrator. */
    public WebServer use(String pathPrefix, Middleware m) {
        String p = pathPrefix.startsWith("/") ? pathPrefix : "/" + pathPrefix;
        if (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
        middleware.add(new Use(p, m));
        return this;
    }

    /**
     * Renders template variables in .js/.mjs files served from {@link #staticFiles} folders. Only the comment form is
     * used there: {@code const user = /*{{ user }}*&#47; null;} and {@code /*{% if x %}*&#47;...}; plain {@code {{ }}} is left
     * untouched, so libraries in the folder keep working. Files without comment tags are served unchanged (with caching).
     * Variables: request attributes set by middleware ({@code req.attr}), template globals, and {@code request}.
     */
    public WebServer renderStaticJs(boolean on) { renderStaticJs = on; return this; }

    /** Sets the folder that {@code res.render(...)} loads templates from (default: the working directory). */
    public WebServer templates(String dir) { templates = new Templates(dir); return this; }
    /** The template engine, e.g. to add filters or globals: {@code server.templates().filter("money", ...)}. */
    public Templates templates() { return templates; }

    /** Serves files from a folder for GET/HEAD requests no route matched; a directory (e.g. "/") serves its index.html. */
    public WebServer staticFiles(String dir) { staticDirs.add(Path.of(dir).toAbsolutePath().normalize()); return this; }

    /** Sets the log sink for access logs and the ready message (default System.out, null = off). Apache combined format. */
    public WebServer logger(Consumer<String> logger) { this.logger = logger == null ? s -> {} : logger; return this; }

    /**
     * Web pages allowed to open WebSockets, e.g. {@code "https://example.com"}, or {@code "*"} for any.
     * By default only pages from this server itself (same host and port) may connect. Clients that send no Origin
     * header (non-browser programs) are always allowed.
     */
    public WebServer allowOrigins(String... origins) {
        Set<String> s = new HashSet<>();
        for (String o : origins) s.add(stripSlash(o).toLowerCase(Locale.ROOT));
        allowedOrigins = Set.copyOf(s);
        return this;
    }

    /** Maximum simultaneous connections (HTTP and WebSocket); more get 503. Default 10000. */
    public WebServer maxConnections(int n) { maxConnections = n; return this; }
    /** Maximum request body size in bytes; larger requests get 413. Default 10 MB. */
    public WebServer maxBodySize(long bytes) { maxBodySize = bytes; return this; }
    /** Time a client gets to send the request line and headers. Default 30 s. Slower clients are disconnected. */
    public WebServer requestTimeout(int millis) { requestTimeoutMs = millis; return this; }
    /** Idle time after which WebSockets are pinged; no answer within the same time closes them. Default 30 s. */
    public WebServer wsPingInterval(int millis) { wsPingIntervalMs = millis; return this; }

    /** Listens on all network interfaces (0.0.0.0), reachable from other machines. */
    public WebServer start(int port) throws IOException { return start("0.0.0.0", port); }

    /**
     * Listens on one address: "127.0.0.1" or "localhost" = this machine only,
     * "0.0.0.0" = all interfaces (reachable from the network), or a specific IP of this machine.
     */
    public WebServer start(String host, int port) throws IOException {
        InetAddress addr = InetAddress.getByName(host);
        server = new ServerSocket(port, 128, addr);
        Thread t = new Thread(this::acceptLoop, "webserver-accept");
        t.start();
        String shown = addr.isAnyLocalAddress() ? "localhost" : addr instanceof Inet6Address ? "[" + addr.getHostAddress() + "]" : addr.getHostAddress();
        logger.accept("WebServer ready on http://" + shown + ":" + port() + (addr.isAnyLocalAddress() ? " (all interfaces)" : ""));
        return this;
    }

    public int port() { return server.getLocalPort(); }

    /** Stops accepting, closes all open connections (WebSockets get onClose) and stops worker threads. */
    public void stop() {
        try { if (server != null) server.close(); } catch (IOException ignored) {}
        for (Socket s : openSockets) try { s.close(); } catch (IOException ignored) {}
        pool.shutdown();
    }

    private static ExecutorService newPool() {
        try { // Java 21+: one cheap virtual thread per connection
            return (ExecutorService) Executors.class.getMethod("newVirtualThreadPerTaskExecutor").invoke(null);
        } catch (ReflectiveOperationException e) {
            return Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "webserver-worker"); t.setDaemon(true); return t; });
        }
    }

    private void acceptLoop() {
        ServerSocket ss = server;
        while (!ss.isClosed()) {
            Socket s;
            try { s = ss.accept(); } catch (IOException e) { if (!ss.isClosed()) e.printStackTrace(); continue; }
            if (openSockets.size() >= maxConnections) { reject(s); continue; }
            openSockets.add(s);
            try { pool.execute(() -> serve(s)); }
            catch (RejectedExecutionException e) { openSockets.remove(s); try { s.close(); } catch (IOException ignored) {} }
        }
    }

    private static void reject(Socket s) {
        try (s) {
            s.setSoTimeout(1000);
            s.getOutputStream().write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 19\r\nConnection: close\r\nRetry-After: 1\r\n\r\nService Unavailable".getBytes(StandardCharsets.ISO_8859_1));
        } catch (IOException ignored) {}
    }

    private void serve(Socket s) {
        String ip = s.getInetAddress().getHostAddress();
        try (s) {
            s.setSoTimeout(requestTimeoutMs);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = new BufferedOutputStream(s.getOutputStream());
            while (true) {
                int first = in.read(); // idle keep-alive wait: bounded by the socket timeout
                if (first < 0) return;
                long deadline = System.nanoTime() + requestTimeoutMs * 1_000_000L;
                String line = readLine(in, first, deadline);
                if (line.isEmpty()) continue;
                ZonedDateTime time = ZonedDateTime.now();
                Request req = null;
                Response res = new Response();
                boolean keepAlive = false, inHandler = false, reading = true;
                boolean[] upgraded = {false};
                long[] fileRange = null;
                try {
                    String[] rl = line.split(" ");
                    if (rl.length != 3 || !rl[2].startsWith("HTTP/") || !rl[1].startsWith("/") && !rl[1].equals("*")) throw new HttpError(400, "Bad Request");
                    Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                    for (int n = 0; ; n++) {
                        String h = readLine(in, in.read(), deadline);
                        if (h.isEmpty()) break;
                        int c = h.indexOf(':');
                        if (c <= 0 || n >= MAX_HEADERS) throw new HttpError(c <= 0 ? 400 : 431, c <= 0 ? "Bad Request" : "Too Many Headers");
                        headers.merge(h.substring(0, c).trim(), h.substring(c + 1).trim(), (a, b) -> a + ", " + b);
                    }
                    String te = headers.get("Transfer-Encoding");
                    boolean chunked = te != null;
                    // only plain "chunked" is supported; anything else could be read differently by a proxy (request smuggling)
                    if (te != null && !te.trim().equalsIgnoreCase("chunked")) throw new HttpError(501, "Unsupported Transfer-Encoding");
                    if (chunked && headers.containsKey("Content-Length")) throw new HttpError(400, "Both Content-Length and Transfer-Encoding");
                    long len = chunked ? 0 : Long.parseLong(headers.getOrDefault("Content-Length", "0").trim());
                    if (len < 0) throw new HttpError(400, "Bad Content-Length");
                    if (len > maxBodySize) throw new HttpError(413, "Payload Too Large");
                    if ("100-continue".equalsIgnoreCase(headers.get("Expect"))) { // client waits for our go before sending the body
                        out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                        out.flush();
                    }
                    long bodyDeadline = System.nanoTime() + (requestTimeoutMs + (chunked ? maxBodySize : len) / 16) * 1_000_000L; // >= 16 KB/s
                    byte[] body = chunked ? readChunked(in, bodyDeadline) : readN(in, (int) len, bodyDeadline);
                    req = new Request(rl[0].toUpperCase(Locale.ROOT), rl[1], rl[2], headers, body, ip);
                    reading = false;
                    String conn = headers.getOrDefault("Connection", "").toLowerCase(Locale.ROOT);
                    keepAlive = req.version.equals("HTTP/1.1") ? !conn.contains("close") : conn.contains("keep-alive");

                    Route wsRoute = "websocket".equalsIgnoreCase(headers.get("Upgrade")) ? match(req, true) : null;
                    Route route = wsRoute == null ? match(req, false) : null;
                    res.request = req;
                    res.templates = templates;
                    Request fReq = req;
                    Response fRes = res;
                    Next end = () -> {
                        if (wsRoute != null) upgrade(s, in, out, fReq, wsRoute.ws, time, upgraded);
                        else if (route != null) route.handler.handle(fReq, fRes);
                        else if (!serveStatic(fReq, fRes)) throw new HttpError(404, "Not Found");
                    };
                    inHandler = true;
                    runChain(chainFor(req.path), 0, req, res, end);
                    inHandler = false;
                    if (upgraded[0]) return;
                    if (res.file != null) fileRange = prepareFile(req, res);
                } catch (HttpError e) {
                    if (upgraded[0]) return;
                    res = errorResponse(res, e.status, e.getMessage() == null ? "" : e.getMessage());
                    if (req == null) keepAlive = false;
                } catch (Json.JsonException e) { // malformed client JSON: the client's fault
                    if (upgraded[0]) return;
                    res = errorResponse(res, 400, "Bad Request: " + e.getMessage());
                } catch (IllegalArgumentException e) {
                    if (inHandler) { // could be a bug in the handler: answer 400 but make it visible
                        System.err.println("400 Bad Request for " + line + " caused by an exception in the handler:");
                        e.printStackTrace();
                    }
                    if (upgraded[0]) return;
                    res = errorResponse(res, 400, "Bad Request");
                    if (req == null) keepAlive = false;
                } catch (IOException e) {
                    if (reading || upgraded[0]) return; // reading the request failed (client too slow or gone), or the WebSocket ended
                    e.printStackTrace();
                    res = errorResponse(res, 500, "Internal Server Error");
                } catch (Throwable e) {
                    if (e instanceof VirtualMachineError && !(e instanceof StackOverflowError)) throw (Error) e;
                    e.printStackTrace();
                    if (upgraded[0]) return;
                    res = errorResponse(res, 500, "Internal Server Error");
                }
                long sent = write(out, req, res, keepAlive, fileRange);
                log(ip, time, line, res.status, sent, req);
                if (!keepAlive) return;
            }
        } catch (IOException | HttpError ignored) {
        } finally {
            openSockets.remove(s);
        }
    }

    private List<Middleware> chainFor(String path) {
        List<Middleware> l = new ArrayList<>();
        for (Use u : middleware)
            if (u.prefix.equals("/") || path.equals(u.prefix) || path.startsWith(u.prefix + "/")) l.add(u.middleware);
        return l;
    }

    private static void runChain(List<Middleware> chain, int i, Request req, Response res, Next end) throws Exception {
        if (i == chain.size()) { end.run(); return; }
        boolean[] called = {false};
        chain.get(i).handle(req, res, () -> {
            if (called[0]) throw new IllegalStateException("next.run() called twice");
            called[0] = true;
            runChain(chain, i + 1, req, res, end);
        });
    }

    /** Error response that keeps headers set so far (e.g. CORS, cookies from middleware) except content-related ones. */
    private static Response errorResponse(Response old, int status, String message) {
        Response r = new Response();
        if (old != null) old.headers.forEach((k, v) -> {
            if (!List.of("content-type", "content-length", "content-range", "content-disposition", "etag", "last-modified", "location")
                    .contains(k.toLowerCase(Locale.ROOT))) r.headers.put(k, new ArrayList<>(v));
        });
        return r.status(status).send(message);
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
        String rel;
        try { rel = decode(req.path); } catch (IllegalArgumentException e) { return false; }
        if (rel.indexOf('\0') >= 0) return false;
        for (Path root : staticDirs) {
            Path f = root.resolve(rel.replaceFirst("^/+", "")).normalize();
            if (!f.startsWith(root)) continue;
            if (Files.isDirectory(f)) {
                if (!req.path.endsWith("/")) { res.redirect(req.path + "/" + (req.queryString.isEmpty() ? "" : "?" + req.queryString)); return true; }
                f = f.resolve("index.html");
            }
            if (!Files.isRegularFile(f)) continue;
            String lower = f.getFileName().toString().toLowerCase(Locale.ROOT);
            if (renderStaticJs && (lower.endsWith(".js") || lower.endsWith(".mjs"))) {
                Map<String, Object> vars = new HashMap<>();
                vars.put("request", req);
                vars.putAll(req.attrs());
                String out;
                try { out = templates.renderCommentTemplate(f, root.relativize(f).toString().replace('\\', '/'), vars); }
                catch (IOException e) { throw new UncheckedIOException(e); }
                if (out != null) { // personalised output: no ETag, always revalidate
                    res.type(Response.mimeType(lower)).header("Cache-Control", "no-cache").send(out.getBytes(StandardCharsets.UTF_8));
                    return true;
                }
            }
            res.file(f);
            return true;
        }
        return false;
    }

    /** Adds caching headers, answers conditional (304) and Range (206/416) requests. Returns {start, length} to stream, or null. */
    private static long[] prepareFile(Request req, Response res) throws IOException {
        Path f = res.file;
        long size = Files.size(f), mtime = Files.getLastModifiedTime(f).toMillis();
        String etag = "W/\"" + Long.toHexString(size) + "-" + Long.toHexString(mtime) + "\"";
        res.header("ETag", etag).header("Accept-Ranges", "bytes")
           .header("Last-Modified", DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(mtime).atZone(ZoneOffset.UTC)));
        if (res.header("Cache-Control") == null) res.header("Cache-Control", "no-cache"); // revalidate: edits show up immediately
        if (res.status != 200) return new long[]{0, size};
        String inm = req.header("If-None-Match");
        if (inm != null ? etagMatches(inm, etag) : notModified(req.header("If-Modified-Since"), mtime)) { res.status(304); return null; }
        String range = req.header("Range"), ifRange = req.header("If-Range");
        if (range != null && range.startsWith("bytes=") && !range.contains(",") && (ifRange == null || ifRange.equals(etag))) {
            String spec = range.substring(6).trim();
            int dash = spec.indexOf('-');
            try {
                if (dash < 0) throw new NumberFormatException();
                String a = spec.substring(0, dash).trim(), b = spec.substring(dash + 1).trim();
                long start, end;
                if (a.isEmpty()) { long n = Long.parseLong(b); if (n <= 0) return unsatisfiable(res, size); start = Math.max(0, size - n); end = size - 1; }
                else {
                    start = Long.parseLong(a);
                    if (start < 0) throw new NumberFormatException();
                    if (start >= size) return unsatisfiable(res, size);
                    end = b.isEmpty() ? size - 1 : Long.parseLong(b);
                    if (end < start) throw new NumberFormatException();
                    end = Math.min(end, size - 1);
                }
                res.status(206).header("Content-Range", "bytes " + start + "-" + end + "/" + size);
                return new long[]{start, end - start + 1};
            } catch (NumberFormatException ignored) { /* malformed Range: send the whole file */ }
        }
        return new long[]{0, size};
    }

    private static long[] unsatisfiable(Response res, long size) {
        res.status(416).header("Content-Range", "bytes */" + size).send(new byte[0]);
        return null;
    }

    private static boolean etagMatches(String header, String etag) {
        String bare = etag.substring(2);
        for (String t : header.split(",")) {
            t = t.trim();
            if (t.equals("*") || t.equals(etag) || t.equals(bare)) return true;
        }
        return false;
    }

    private static boolean notModified(String ims, long mtime) {
        if (ims == null) return false;
        try { return mtime / 1000 <= ZonedDateTime.parse(ims, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond(); }
        catch (DateTimeParseException e) { return false; }
    }

    private boolean originAllowed(String origin, String host) {
        String o = stripSlash(origin).toLowerCase(Locale.ROOT);
        Set<String> allowed = allowedOrigins;
        if (allowed.contains("*") || allowed.contains(o)) return true;
        if (!allowed.isEmpty() || host == null) return false;
        try { String auth = new URI(o).getRawAuthority(); return auth != null && auth.equalsIgnoreCase(host.trim()); }
        catch (URISyntaxException e) { return false; }
    }

    private static String stripSlash(String s) { return s.endsWith("/") ? s.substring(0, s.length() - 1) : s; }

    private void upgrade(Socket s, InputStream in, OutputStream out, Request req, WebSocket.Handler h, ZonedDateTime time, boolean[] upgraded) throws Exception {
        String key = req.header("Sec-WebSocket-Key");
        if (key == null) throw new HttpError(400, "Missing Sec-WebSocket-Key");
        String origin = req.header("Origin");
        if (origin != null && !originAllowed(origin, req.header("Host"))) throw new HttpError(403, "Origin not allowed");
        String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
            .digest((key.trim() + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.ISO_8859_1)));
        out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        upgraded[0] = true; // from here on the connection belongs to the WebSocket
        log(req.ip, time, req.method + " " + req.target + " " + req.version, 101, 0, req);
        s.setSoTimeout(wsPingIntervalMs);
        new WebSocket(s, out, req).run(h, in);
    }

    private static long write(OutputStream out, Request req, Response res, boolean keepAlive, long[] fileRange) throws IOException {
        boolean noBody = res.status < 200 || res.status == 204 || res.status == 304;
        boolean streamFile = fileRange != null && res.file != null;
        long len = streamFile ? fileRange[1] : res.body.length;
        StringBuilder sb = new StringBuilder("HTTP/1.1 ").append(res.status).append(' ').append(REASONS.getOrDefault(res.status, "")).append("\r\n");
        if (res.header("Date") == null) res.header("Date", DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC)));
        if (!noBody) {
            res.header("Content-Length", String.valueOf(len));
            if (len > 0 && res.header("Content-Type") == null) res.header("Content-Type", "application/octet-stream");
        } else res.removeHeader("Content-Length");
        res.header("Connection", keepAlive ? "keep-alive" : "close");
        res.headers.forEach((k, vs) -> { for (String v : vs) sb.append(k).append(": ").append(v).append("\r\n"); });
        out.write(sb.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1));
        long sent = 0;
        if (!noBody && (req == null || !req.method.equals("HEAD"))) {
            if (streamFile) {
                try (FileChannel ch = FileChannel.open(res.file)) {
                    InputStream fin = Channels.newInputStream(ch.position(fileRange[0]));
                    byte[] buf = new byte[64 * 1024];
                    while (sent < len) {
                        int n = fin.read(buf, 0, (int) Math.min(buf.length, len - sent));
                        if (n < 0) throw new EOFException("File shrank while sending: " + res.file);
                        out.write(buf, 0, n);
                        sent += n;
                    }
                }
            } else { out.write(res.body); sent = res.body.length; }
        }
        out.flush();
        return sent;
    }

    private void log(String ip, ZonedDateTime time, String requestLine, int status, long bytes, Request req) {
        String ref = req == null ? null : req.header("Referer"), ua = req == null ? null : req.header("User-Agent");
        logger.accept(ip + " - - [" + LOG_TIME.format(time) + "] \"" + esc(requestLine) + "\" " + status + " " + (bytes == 0 ? "-" : bytes)
            + " \"" + (ref == null ? "-" : esc(ref)) + "\" \"" + (ua == null ? "-" : esc(ua)) + "\"");
    }

    private static String esc(String s) { return s.replace("\\", "\\\\").replace("\"", "\\\""); }

    private static String[] split(String path) { return Arrays.stream(path.split("/")).filter(x -> !x.isEmpty()).toArray(String[]::new); }

    /** Percent-decodes a path segment ('+' stays '+'). */
    private static String decode(String s) { return URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8); }

    /** Reads one line (first byte already read); throws SocketTimeoutException past the deadline, EOFException at end of stream. */
    private static String readLine(InputStream in, int c, long deadline) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        while (c != '\n') {
            if (c < 0) throw new EOFException();
            if (System.nanoTime() > deadline) throw new SocketTimeoutException("Request took too long");
            if (b.size() >= MAX_LINE) throw new HttpError(431, "Line Too Long");
            b.write(c);
            c = in.read();
        }
        byte[] a = b.toByteArray();
        int n = a.length > 0 && a[a.length - 1] == '\r' ? a.length - 1 : a.length;
        return new String(a, 0, n, StandardCharsets.ISO_8859_1);
    }

    private static byte[] readN(InputStream in, int n, long deadline) throws IOException {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            if (System.nanoTime() > deadline) throw new SocketTimeoutException("Body upload too slow");
            int r = in.read(b, off, Math.min(n - off, 64 * 1024));
            if (r < 0) throw new EOFException();
            off += r;
        }
        return b;
    }

    private byte[] readChunked(InputStream in, long deadline) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        while (true) {
            String l = readLine(in, in.read(), deadline);
            int semi = l.indexOf(';');
            int n = Integer.parseInt((semi < 0 ? l : l.substring(0, semi)).trim(), 16);
            if (n < 0) throw new HttpError(400, "Bad Chunk");
            if (n == 0) {
                String t;
                do { t = readLine(in, in.read(), deadline); } while (!t.isEmpty());
                return b.toByteArray();
            }
            if (b.size() + (long) n > maxBodySize) throw new HttpError(413, "Payload Too Large");
            b.write(readN(in, n, deadline));
            readLine(in, in.read(), deadline);
        }
    }
}
