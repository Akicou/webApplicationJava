package io.github.akicou.webapp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** An outgoing HTTP response. Defaults to 200 with an empty body. */
public final class Response {
    int status = 200;
    final Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    byte[] body = new byte[0];

    private static final Map<String, String> MIME = Map.ofEntries(
        Map.entry("html", "text/html; charset=utf-8"), Map.entry("htm", "text/html; charset=utf-8"),
        Map.entry("css", "text/css; charset=utf-8"), Map.entry("js", "text/javascript; charset=utf-8"),
        Map.entry("mjs", "text/javascript; charset=utf-8"), Map.entry("json", "application/json"),
        Map.entry("txt", "text/plain; charset=utf-8"), Map.entry("xml", "application/xml"),
        Map.entry("svg", "image/svg+xml"), Map.entry("png", "image/png"), Map.entry("jpg", "image/jpeg"),
        Map.entry("jpeg", "image/jpeg"), Map.entry("gif", "image/gif"), Map.entry("webp", "image/webp"),
        Map.entry("ico", "image/x-icon"), Map.entry("pdf", "application/pdf"), Map.entry("wasm", "application/wasm"),
        Map.entry("woff", "font/woff"), Map.entry("woff2", "font/woff2"), Map.entry("mp4", "video/mp4"),
        Map.entry("mp3", "audio/mpeg"));

    public static String mimeType(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? "application/octet-stream" : MIME.getOrDefault(fileName.substring(dot + 1).toLowerCase(Locale.ROOT), "application/octet-stream");
    }

    public int status() { return status; }
    public Response status(int code) { status = code; return this; }
    public Response header(String name, String value) { headers.put(name, value); return this; }
    public String header(String name) { return headers.get(name); }
    public Response type(String contentType) { return header("Content-Type", contentType); }
    public Response send(byte[] bytes) { body = bytes; return this; }
    public Response send(String text) { headers.putIfAbsent("Content-Type", "text/plain; charset=utf-8"); return send(text.getBytes(StandardCharsets.UTF_8)); }
    public Response html(String html) { return type("text/html; charset=utf-8").send(html.getBytes(StandardCharsets.UTF_8)); }
    /** Serializes a Map, List, etc. to JSON. */
    public Response json(Object value) { return type("application/json").send(Json.stringify(value).getBytes(StandardCharsets.UTF_8)); }
    public Response redirect(String location) { return status(302).header("Location", location); }

    /** Sends a file (e.g. an HTML page) with a Content-Type from its extension; 404 if missing. */
    public Response file(Path file) {
        if (!Files.isRegularFile(file)) return status(404).send("Not Found");
        try { return type(mimeType(file.getFileName().toString())).send(Files.readAllBytes(file)); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }
    public Response file(String file) { return file(Path.of(file)); }
}
