package webapp;

import java.lang.reflect.Array;
import java.math.BigInteger;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Minimal JSON: Map/List/array/record/String/Number/Boolean/null to JSON and back. */
public final class Json {
    private Json() {}

    /** Maximum nesting of objects/arrays, guarding against stack overflows and cyclic references. */
    public static final int MAX_DEPTH = 1000;

    /** Thrown for malformed JSON. A client error: the server answers 400 without logging a stack trace. */
    public static class JsonException extends IllegalArgumentException {
        public JsonException(String message) { super(message); }
    }

    public static String stringify(Object o) { StringBuilder sb = new StringBuilder(); write(sb, o, 0); return sb.toString(); }

    private static void write(StringBuilder sb, Object o, int depth) {
        if (depth > MAX_DEPTH) throw new IllegalArgumentException("JSON nested deeper than " + MAX_DEPTH + " levels (cyclic reference?)");
        if (o == null) sb.append("null");
        else if (o instanceof CharSequence || o instanceof Character) str(sb, o.toString());
        else if (o instanceof Double d && (d.isNaN() || d.isInfinite()) || o instanceof Float f && (f.isNaN() || f.isInfinite())) sb.append("null");
        else if (o instanceof Number || o instanceof Boolean) sb.append(o);
        else if (o instanceof Map<?, ?> m) {
            sb.append('{'); boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) sb.append(','); first = false;
                str(sb, String.valueOf(e.getKey())); sb.append(':'); write(sb, e.getValue(), depth + 1);
            }
            sb.append('}');
        } else if (o instanceof Iterable<?> it) {
            sb.append('['); boolean first = true;
            for (Object v : it) { if (!first) sb.append(','); first = false; write(sb, v, depth + 1); }
            sb.append(']');
        } else if (o instanceof Record r) {
            sb.append('{'); boolean first = true;
            for (java.lang.reflect.RecordComponent rc : r.getClass().getRecordComponents()) {
                if (!first) sb.append(','); first = false;
                str(sb, rc.getName()); sb.append(':');
                java.lang.reflect.Method acc = rc.getAccessor();
                try { if (!acc.canAccess(r)) acc.setAccessible(true); write(sb, acc.invoke(r), depth + 1); }
                catch (ReflectiveOperationException | RuntimeException e) { throw new IllegalArgumentException("Cannot read record component " + rc.getName(), e); }
            }
            sb.append('}');
        } else if (o.getClass().isArray()) {
            sb.append('[');
            for (int i = 0, n = Array.getLength(o); i < n; i++) { if (i > 0) sb.append(','); write(sb, Array.get(o, i), depth + 1); }
            sb.append(']');
        } else str(sb, o.toString());
    }

    private static void str(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> { if (c < 0x20) sb.append(String.format("\\u%04x", (int) c)); else sb.append(c); }
            }
        }
        sb.append('"');
    }

    /** Parses JSON into Map (LinkedHashMap), List, String, Long/BigInteger, Double, Boolean or null. */
    public static Object parse(String s) {
        P p = new P(s); Object v = p.val(); p.ws();
        if (p.i < s.length()) throw p.err();
        return v;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String s) {
        Object v = parse(s);
        if (v instanceof Map) return (Map<String, Object>) v;
        throw new JsonException("JSON is not an object");
    }

    private static final Pattern NUM = Pattern.compile("-?(?:0|[1-9]\\d*)(\\.\\d+)?([eE][+-]?\\d+)?");

    private static final class P {
        final String s; int i, depth;
        P(String s) { this.s = s; }
        JsonException err() { return new JsonException("Invalid JSON at index " + i); }
        void ws() { while (i < s.length() && " \t\r\n".indexOf(s.charAt(i)) >= 0) i++; }
        char peek() { ws(); if (i >= s.length()) throw err(); return s.charAt(i); }
        void expect(char c) { if (peek() != c) throw err(); i++; }
        boolean next(char more, char end) { char c = peek(); if (c == more || c == end) { i++; return c == more; } throw err(); }

        Object val() {
            char c = peek();
            if ((c == '{' || c == '[') && ++depth > MAX_DEPTH) throw new JsonException("JSON nested deeper than " + MAX_DEPTH + " levels");
            if (c == '{') {
                i++; Map<String, Object> m = new LinkedHashMap<>();
                if (peek() == '}') { i++; depth--; return m; }
                do { if (peek() != '"') throw err(); String k = str(); expect(':'); m.put(k, val()); } while (next(',', '}'));
                depth--;
                return m;
            }
            if (c == '[') {
                i++; List<Object> l = new ArrayList<>();
                if (peek() == ']') { i++; depth--; return l; }
                do l.add(val()); while (next(',', ']'));
                depth--;
                return l;
            }
            if (c == '"') return str();
            if (s.startsWith("true", i)) { i += 4; return Boolean.TRUE; }
            if (s.startsWith("false", i)) { i += 5; return Boolean.FALSE; }
            if (s.startsWith("null", i)) { i += 4; return null; }
            Matcher m = NUM.matcher(s).region(i, s.length());
            if (!m.lookingAt()) throw err();
            String t = m.group(); i = m.end();
            if (m.group(1) == null && m.group(2) == null) {
                try { return Long.parseLong(t); } catch (NumberFormatException e) { return new BigInteger(t); }
            }
            return Double.parseDouble(t);
        }

        String str() {
            i++; StringBuilder b = new StringBuilder();
            while (true) {
                if (i >= s.length()) throw err();
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c < 0x20) throw err();
                if (c != '\\') { b.append(c); continue; }
                if (i >= s.length()) throw err();
                switch (s.charAt(i++)) {
                    case '"' -> b.append('"');
                    case '\\' -> b.append('\\');
                    case '/' -> b.append('/');
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'n' -> b.append('\n');
                    case 'r' -> b.append('\r');
                    case 't' -> b.append('\t');
                    case 'u' -> {
                        int v = 0;
                        for (int k = 0; k < 4; k++) {
                            int d = i < s.length() ? Character.digit(s.charAt(i++), 16) : -1;
                            if (d < 0) throw err();
                            v = v * 16 + d;
                        }
                        b.append((char) v);
                    }
                    default -> throw err();
                }
            }
        }
    }
}
