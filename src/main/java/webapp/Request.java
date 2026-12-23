package webapp;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** An incoming HTTP request. */
public final class Request {
    final String method, target, path, queryString, version, ip;
    final Map<String, String> headers;
    final Map<String, String> params = new LinkedHashMap<>();
    final byte[] body;
    private Map<String, List<String>> query;
    private Map<String, String> cookies, form;
    private List<UploadedFile> files;
    private final Map<String, Object> attrs = new LinkedHashMap<>();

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
    /** Address of the connected client (behind a reverse proxy: the proxy; see the X-Forwarded-For header). */
    public String ip() { return ip; }
    public String queryString() { return queryString; }
    /** Headers, case-insensitive keys. */
    public Map<String, String> headers() { return Collections.unmodifiableMap(headers); }
    public String header(String name) { return headers.get(name); }
    /** Path parameters, e.g. {@code :id} in {@code /users/:id}, or {@code *} for a wildcard. */
    public Map<String, String> params() { return Collections.unmodifiableMap(params); }
    public String param(String name) { return params.get(name); }

    /** Query parameters; for repeated names ({@code ?tag=a&tag=b}) the last value wins, see {@link #queryAll}. */
    public Map<String, String> queryMap() { return lastValues(queryMulti()); }
    public String query(String name) { List<String> l = queryMulti().get(name); return l == null ? null : l.get(l.size() - 1); }
    /** All values of a repeated query parameter, in order; empty list if absent. */
    public List<String> queryAll(String name) { return List.copyOf(queryMulti().getOrDefault(name, List.of())); }

    /**
     * Stores a value for the rest of this request, e.g. the logged-in user set by a middleware.
     * Handlers read it with {@link #attr(String)}; templates rendered with {@code res.render} see it as a variable.
     */
    public Request attr(String name, Object value) { attrs.put(name, value); return this; }
    /** A value stored with {@link #attr(String, Object)}, or null. */
    @SuppressWarnings("unchecked")
    public <T> T attr(String name) { return (T) attrs.get(name); }
    public Map<String, Object> attrs() { return Collections.unmodifiableMap(attrs); }

    /** Cookies sent by the browser. */
    public Map<String, String> cookies() {
        if (cookies == null) {
            Map<String, String> m = new LinkedHashMap<>();
            String h = header("Cookie");
            if (h != null) for (String part : h.split(";")) {
                int e = part.indexOf('=');
                if (e <= 0) continue;
                String v = part.substring(e + 1).trim();
                if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) v = v.substring(1, v.length() - 1);
                m.putIfAbsent(part.substring(0, e).trim(), v);
            }
            cookies = m;
        }
        return Collections.unmodifiableMap(cookies);
    }
    public String cookie(String name) { return cookies().get(name); }

    /** Fields of a submitted HTML form (application/x-www-form-urlencoded or multipart/form-data). */
    public Map<String, String> form() { parseBody(); return Collections.unmodifiableMap(form); }
    /** Files uploaded with a multipart/form-data form. */
    public List<UploadedFile> files() { parseBody(); return Collections.unmodifiableList(files); }
    /** The first uploaded file of a form field, or null. */
    public UploadedFile file(String field) { parseBody(); return files.stream().filter(f -> f.field().equals(field)).findFirst().orElse(null); }

    public byte[] bodyBytes() { return body.clone(); }
    public String body() { return new String(body, StandardCharsets.UTF_8); }
    /** Parses the body as JSON (Map, List, ...). Malformed JSON throws {@link Json.JsonException}, answered as 400. */
    public Object json() { return Json.parse(body()); }

    /** Query params, then form fields or JSON-object body fields, then path params, merged into one map (later wins). */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>(queryMap());
        String ct = Objects.toString(header("Content-Type"), "").toLowerCase(Locale.ROOT);
        if (body.length > 0) {
            if (ct.startsWith("application/x-www-form-urlencoded") || ct.startsWith("multipart/form-data")) m.putAll(form());
            else if (ct.contains("json")) { Object j = json(); if (j instanceof Map<?, ?> jm) jm.forEach((k, v) -> m.put(String.valueOf(k), v)); }
        }
        m.putAll(params);
        return m;
    }

    /** Parses {@code a=1&b=two} into a map (URL-decoded, last value wins). */
    public static Map<String, String> parseForm(String s) { return lastValues(parseFormAll(s)); }

    /** Parses {@code a=1&a=2} into a map of all values per name (URL-decoded). */
    public static Map<String, List<String>> parseFormAll(String s) {
        Map<String, List<String>> m = new LinkedHashMap<>();
        for (String pair : s.split("&")) {
            if (pair.isEmpty()) continue;
            int e = pair.indexOf('=');
            String k = e < 0 ? pair : pair.substring(0, e), v = e < 0 ? "" : pair.substring(e + 1);
            m.computeIfAbsent(URLDecoder.decode(k, StandardCharsets.UTF_8), x -> new ArrayList<>()).add(URLDecoder.decode(v, StandardCharsets.UTF_8));
        }
        return m;
    }

    private Map<String, List<String>> queryMulti() { if (query == null) query = parseFormAll(queryString); return query; }

    private static Map<String, String> lastValues(Map<String, List<String>> multi) {
        Map<String, String> m = new LinkedHashMap<>();
        multi.forEach((k, v) -> m.put(k, v.get(v.size() - 1)));
        return Collections.unmodifiableMap(m);
    }

    private void parseBody() {
        if (form != null) return;
        Map<String, String> f = new LinkedHashMap<>();
        List<UploadedFile> up = new ArrayList<>();
        String ct = Objects.toString(header("Content-Type"), "");
        String lc = ct.toLowerCase(Locale.ROOT);
        if (lc.startsWith("application/x-www-form-urlencoded")) f.putAll(parseForm(body()));
        else if (lc.startsWith("multipart/form-data")) parseMultipart(ct, body, f, up);
        files = up;
        form = f;
    }

    private static final Pattern BOUNDARY = Pattern.compile("boundary=(?:\"([^\"]+)\"|([^;\\s]+))", Pattern.CASE_INSENSITIVE);

    private static void parseMultipart(String contentType, byte[] b, Map<String, String> fields, List<UploadedFile> files) {
        Matcher m = BOUNDARY.matcher(contentType);
        if (!m.find()) throw new IllegalArgumentException("multipart/form-data without boundary");
        byte[] delim = ("--" + (m.group(1) != null ? m.group(1) : m.group(2))).getBytes(StandardCharsets.ISO_8859_1);
        byte[] next = ("\r\n" + new String(delim, StandardCharsets.ISO_8859_1)).getBytes(StandardCharsets.ISO_8859_1);
        int pos = indexOf(b, delim, 0);
        if (pos < 0) throw new IllegalArgumentException("Malformed multipart body");
        while (true) {
            pos += delim.length;
            if (pos + 1 < b.length && b[pos] == '-' && b[pos + 1] == '-') return; // closing delimiter
            if (pos + 1 >= b.length || b[pos] != '\r' || b[pos + 1] != '\n') throw new IllegalArgumentException("Malformed multipart body");
            pos += 2;
            int headEnd = indexOf(b, new byte[]{'\r', '\n', '\r', '\n'}, pos);
            if (headEnd < 0) throw new IllegalArgumentException("Malformed multipart body");
            int end = indexOf(b, next, headEnd + 4);
            if (end < 0) throw new IllegalArgumentException("Malformed multipart body");
            String disposition = "", type = "application/octet-stream";
            for (String line : new String(b, pos, headEnd - pos, StandardCharsets.UTF_8).split("\r\n")) {
                int c = line.indexOf(':');
                if (c < 0) continue;
                String hn = line.substring(0, c).trim(), hv = line.substring(c + 1).trim();
                if (hn.equalsIgnoreCase("Content-Disposition")) disposition = hv;
                else if (hn.equalsIgnoreCase("Content-Type")) type = hv;
            }
            String name = dispositionParam(disposition, "name"), fileName = dispositionParam(disposition, "filename");
            byte[] data = Arrays.copyOfRange(b, headEnd + 4, end);
            if (name != null) {
                if (fileName == null) fields.put(name, new String(data, StandardCharsets.UTF_8));
                else if (!fileName.isEmpty()) files.add(new UploadedFile(name, fileName, type, data)); // empty = no file chosen
            }
            pos = end + 2;
        }
    }

    private static String dispositionParam(String disposition, String name) {
        Matcher m = Pattern.compile("(?:^|;)\\s*" + name + "=(?:\"((?:[^\"\\\\]|\\\\.)*)\"|([^;]*))", Pattern.CASE_INSENSITIVE).matcher(disposition);
        if (!m.find()) return null;
        return m.group(1) != null ? m.group(1).replaceAll("\\\\(.)", "$1") : m.group(2).trim();
    }

    private static int indexOf(byte[] hay, byte[] needle, int from) {
        outer:
        for (int i = Math.max(from, 0), last = hay.length - needle.length; i <= last; i++) {
            for (int j = 0; j < needle.length; j++) if (hay[i + j] != needle[j]) continue outer;
            return i;
        }
        return -1;
    }
}
