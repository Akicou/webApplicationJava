package io.github.akicou.webapp;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** An incoming HTTP request. */
public final class Request {
    final String method, target, path, queryString, version, ip;
    final Map<String, String> headers;
    final Map<String, String> params = new LinkedHashMap<>();
    final byte[] body;
    private Map<String, String> query;

    Request(String method, String target, String version, Map<String, String> headers, byte[] body, String ip) {
        this.method = method; this.target = target; this.version = version; this.headers = headers; this.body = body; this.ip = ip;
        int q = target.indexOf('?');
        this.path = q < 0 ? target : target.substring(0, q);
        this.queryString = q < 0 ? "" : target.substring(q + 1);
    }

    public String method() { return method; }
    public String path() { return path; }
    public String target() { return target; }
    public String version() { return version; }
    public String ip() { return ip; }
    public String queryString() { return queryString; }
    /** Headers, case-insensitive keys. */
    public Map<String, String> headers() { return Collections.unmodifiableMap(headers); }
    public String header(String name) { return headers.get(name); }
    /** Path parameters, e.g. {@code :id} in {@code /users/:id}, or {@code *} for a wildcard. */
    public Map<String, String> params() { return Collections.unmodifiableMap(params); }
    public String param(String name) { return params.get(name); }
    public Map<String, String> queryMap() { if (query == null) query = parseForm(queryString); return Collections.unmodifiableMap(query); }
    public String query(String name) { return queryMap().get(name); }
    public byte[] bodyBytes() { return body.clone(); }
    public String body() { return new String(body, StandardCharsets.UTF_8); }
    /** Parses the body as JSON (Map, List, ...). */
    public Object json() { return Json.parse(body()); }

    /** Query params, then form or JSON-object body fields, then path params, merged into one map (later wins). */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>(queryMap());
        String ct = Objects.toString(header("Content-Type"), "").toLowerCase(Locale.ROOT);
        if (body.length > 0) {
            if (ct.startsWith("application/x-www-form-urlencoded")) m.putAll(parseForm(body()));
            else if (ct.contains("json")) { Object j = json(); if (j instanceof Map<?, ?> jm) jm.forEach((k, v) -> m.put(String.valueOf(k), v)); }
        }
        m.putAll(params);
        return m;
    }

    /** Parses {@code a=1&b=two} into a map (URL-decoded, last value wins). */
    public static Map<String, String> parseForm(String s) {
        Map<String, String> m = new LinkedHashMap<>();
        for (String pair : s.split("&")) {
            if (pair.isEmpty()) continue;
            int e = pair.indexOf('=');
            String k = e < 0 ? pair : pair.substring(0, e), v = e < 0 ? "" : pair.substring(e + 1);
            m.put(URLDecoder.decode(k, StandardCharsets.UTF_8), URLDecoder.decode(v, StandardCharsets.UTF_8));
        }
        return m;
    }
}
