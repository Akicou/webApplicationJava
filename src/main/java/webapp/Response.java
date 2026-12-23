package webapp;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** An outgoing HTTP response. Defaults to 200 with an empty body. */
public final class Response {
    int status = 200;
    final Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    byte[] body = new byte[0];
    Path file; // streamed by the server (supports ETag/304 and Range requests)
    Templates templates; // set by the server
    Request request;     // set by the server
    private static volatile Templates fallbackTemplates;

    private static final Map<String, String> MIME = Map.ofEntries(
        Map.entry("html", "text/html; charset=utf-8"), Map.entry("htm", "text/html; charset=utf-8"),
        Map.entry("css", "text/css; charset=utf-8"), Map.entry("js", "text/javascript; charset=utf-8"),
        Map.entry("mjs", "text/javascript; charset=utf-8"), Map.entry("json", "application/json"),
        Map.entry("txt", "text/plain; charset=utf-8"), Map.entry("xml", "application/xml"),
        Map.entry("svg", "image/svg+xml"), Map.entry("png", "image/png"), Map.entry("jpg", "image/jpeg"),
        Map.entry("jpeg", "image/jpeg"), Map.entry("gif", "image/gif"), Map.entry("webp", "image/webp"),
        Map.entry("ico", "image/x-icon"), Map.entry("pdf", "application/pdf"), Map.entry("wasm", "application/wasm"),
        Map.entry("woff", "font/woff"), Map.entry("woff2", "font/woff2"), Map.entry("mp4", "video/mp4"),
        Map.entry("webm", "video/webm"), Map.entry("mp3", "audio/mpeg"), Map.entry("wav", "audio/wav"));

    public static String mimeType(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? "application/octet-stream" : MIME.getOrDefault(fileName.substring(dot + 1).toLowerCase(Locale.ROOT), "application/octet-stream");
    }

    public int status() { return status; }
    public Response status(int code) { status = code; return this; }

    /** Sets a header, replacing earlier values. Line breaks are rejected (prevents header injection). */
    public Response header(String name, String value) {
        List<String> l = new ArrayList<>(1);
        l.add(checkHeader(name, value));
        headers.put(name, l);
        return this;
    }

    /** Adds a header value, keeping earlier ones (for headers that may repeat). */
    public Response addHeader(String name, String value) {
        headers.computeIfAbsent(name, k -> new ArrayList<>()).add(checkHeader(name, value));
        return this;
    }

    /** First value of a header, or null. */
    public String header(String name) { List<String> l = headers.get(name); return l == null || l.isEmpty() ? null : l.get(0); }
    public List<String> headerValues(String name) { return List.copyOf(headers.getOrDefault(name, List.of())); }
    public Response removeHeader(String name) { headers.remove(name); return this; }
    public Response type(String contentType) { return header("Content-Type", contentType); }

    /** Sets a cookie with secure defaults: {@code Path=/; HttpOnly; SameSite=Lax} (JavaScript cannot read it). */
    public Response cookie(String name, String value) { return cookie(name, value, "Path=/; HttpOnly; SameSite=Lax"); }

    /**
     * Sets a cookie with your own attributes, e.g. {@code "Path=/; Max-Age=3600"}. Can be called several times.
     * The value may not contain spaces, quotes, commas, semicolons or backslashes: URL-encode it if needed.
     */
    public Response cookie(String name, String value, String attributes) {
        if (name == null || name.isEmpty() || !name.chars().allMatch(c -> c > 32 && c < 127 && "()<>@,;:\\\"/[]?={}".indexOf(c) < 0))
            throw new IllegalArgumentException("Invalid cookie name: " + name);
        if (!value.chars().allMatch(c -> c > 32 && c < 127 && c != '"' && c != ',' && c != ';' && c != '\\'))
            throw new IllegalArgumentException("Invalid cookie value for " + name + " (URL-encode it)");
        return addHeader("Set-Cookie", name + "=" + value + (attributes == null || attributes.isEmpty() ? "" : "; " + attributes));
    }

    /** Deletes a cookie in the browser (Path must match how it was set; default "/"). */
    public Response clearCookie(String name) { return cookie(name, "", "Path=/; Max-Age=0"); }

    public Response send(byte[] bytes) { body = bytes; file = null; return this; }
    public Response send(String text) {
        if (header("Content-Type") == null) type("text/plain; charset=utf-8");
        return send(text.getBytes(StandardCharsets.UTF_8));
    }
    public Response html(String html) { return type("text/html; charset=utf-8").send(html.getBytes(StandardCharsets.UTF_8)); }
    /** Serializes a Map, List, etc. to JSON. */
    public Response json(Object value) { return type("application/json").send(Json.stringify(value).getBytes(StandardCharsets.UTF_8)); }
    /**
     * Renders a template (see {@link Templates}); Content-Type from its extension (.html, .js, .css, ...). Variables: the request's attributes ({@code req.attr}),
     * then {@code model} (wins on clashes), plus {@code request}. Template names are relative to the server's
     * template folder ({@code server.templates("views")}; default: the working directory).
     */
    public Response render(String template, Map<String, ?> model) {
        Templates t = templates;
        if (t == null) {
            if (fallbackTemplates == null) fallbackTemplates = new Templates(".");
            t = fallbackTemplates;
        }
        Map<String, Object> vars = new HashMap<>();
        if (request != null) { vars.put("request", request); vars.putAll(request.attrs()); }
        if (model != null) vars.putAll(model);
        String type = mimeType(template);
        if (type.equals("application/octet-stream")) type = "text/html; charset=utf-8";
        return type(type).send(t.render(template, vars).getBytes(StandardCharsets.UTF_8));
    }
    public Response render(String template) { return render(template, Map.of()); }

    public Response redirect(String location) { return status(302).header("Location", location); }

    /**
     * Sends a file (e.g. an HTML page) with a Content-Type from its extension; 404 if missing.
     * The file is streamed, not loaded into memory, and supports browser caching (ETag/304) and Range requests (video seeking).
     */
    public Response file(Path path) {
        if (!Files.isRegularFile(path)) { status(404); return send("Not Found"); }
        body = new byte[0];
        file = path;
        return type(mimeType(path.getFileName().toString()));
    }
    public Response file(String path) { return file(Path.of(path)); }

    private static String checkHeader(String name, String value) {
        if (name == null || name.isEmpty() || !name.chars().allMatch(c -> c > 32 && c < 127 && c != ':'))
            throw new IllegalArgumentException("Invalid header name: " + name);
        if (value == null) throw new IllegalArgumentException("Header " + name + " has a null value");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n' || c == 0) throw new IllegalArgumentException("Header " + name + " contains a line break (header injection?)");
        }
        return value;
    }
}
