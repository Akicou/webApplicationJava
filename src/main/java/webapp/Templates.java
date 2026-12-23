package webapp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * HTML templates with Jinja-like syntax. Output is HTML-escaped by default.
 * <pre>
 * {{ user.name }}                         escaped output; {{ html | raw }} for trusted HTML
 * {{ name | upper }}  {{ list | join(", ") }}  {{ x | default("none") }}
 * {% if a and not b %}..{% elif x == 2 %}..{% else %}..{% endif %}
 * {% for item in items %}{{ loop.index }}{% else %}empty{% endfor %}   {% for key, value in map %}
 * {% set total = price * 2 %}   {% include "partials/nav.html" %}   {# comment #}
 * {% extends "layout.html" %}  with  {% block content %}..{% endblock %}
 * </pre>
 * A line containing only a {% tag %} or {# comment #} is removed entirely, so templates stay readable without leaving blank lines.
 * <p>JavaScript: in .js/.mjs/.json templates {{ x }} prints a JavaScript value (JSON) instead of escaped HTML. In any template,
 * the comment form keeps the source valid JavaScript: {@code const user = /*{{ user }}*&#47; null;} prints {@code const user = {"name":"Ann"};}
 * (the placeholder literal after the comment is replaced), and {@code /*{% if x %}*&#47; ... /*{% endif %}*&#47;} works for tags.
 * Templates are re-read when the file changes. Template names are relative to the root folder and cannot leave it.
 */
public final class Templates {
    /** A filter: {@code {{ value | name(arg1, arg2) }}}. */
    @FunctionalInterface public interface Filter { Object apply(Object value, List<Object> args); }

    /** A string that is already safe HTML and is printed without escaping. */
    public static final class SafeHtml {
        private final String html;
        public SafeHtml(String html) { this.html = html; }
        @Override public String toString() { return html; }
        @Override public boolean equals(Object o) { return o instanceof SafeHtml s && s.html.equals(html); }
        @Override public int hashCode() { return html.hashCode(); }
    }

    /** Syntax or rendering error, with template name and line. */
    public static class TemplateException extends RuntimeException {
        public TemplateException(String message) { super(message); }
        public TemplateException(String message, Throwable cause) { super(message, cause); }
    }

    private final Path root;
    private final Map<String, Filter> filters = new ConcurrentHashMap<>();
    private final Map<String, Function<List<Object>, Object>> functions = new ConcurrentHashMap<>();
    private final Map<String, Object> globals = new ConcurrentHashMap<>();
    private final Map<Path, Cached> cache = new ConcurrentHashMap<>();
    private final Map<Path, Cached> staticCache = new ConcurrentHashMap<>(); // tpl == null: file has no comment tags

    private record Cached(long mtime, long size, Tpl tpl) {}

    public Templates(String root) { this(Path.of(root)); }

    public Templates(Path root) {
        this.root = root.toAbsolutePath().normalize();
        builtins();
    }

    /** Adds or replaces a filter. */
    public Templates filter(String name, Filter f) { filters.put(name, f); return this; }
    /** Adds a function callable as {@code {{ name(a, b) }}}. Built in: range(n), range(start, end). */
    public Templates function(String name, Function<List<Object>, Object> f) { functions.put(name, f); return this; }
    /** A variable available in every template (the model passed to render wins on name clashes). */
    public Templates global(String name, Object value) { globals.put(name, value); return this; }

    /** Renders a template file (path relative to the root folder) with the given variables. */
    public String render(String name, Map<String, ?> model) {
        Ctx c = new Ctx(model);
        StringBuilder out = new StringBuilder();
        renderTemplate(load(name), c, out, Map.of(), 0);
        return out.toString();
    }

    /** Renders template source given as a string ({% include %} and {% extends %} still load files from the root). */
    public String renderString(String source, Map<String, ?> model) {
        Ctx c = new Ctx(model);
        StringBuilder out = new StringBuilder();
        renderTemplate(new Parser("<string>", source).parse(), c, out, Map.of(), 0);
        return out.toString();
    }

    /**
     * Renders a static file that uses only the comment form (/*{{ x }}*&#47;, /*{% tag %}*&#47;); plain {{ }} is left alone.
     * Returns null if the file contains no comment tags (or is not UTF-8), so it can be served unchanged.
     * The caller is responsible for the path being allowed. {% include %}/{% extends %} still load from the template root.
     */
    String renderCommentTemplate(Path file, String displayName, Map<String, ?> model) throws IOException {
        long mtime = Files.getLastModifiedTime(file).toMillis(), size = Files.size(file);
        Cached c = staticCache.get(file);
        if (c == null || c.mtime != mtime || c.size != size) {
            Tpl tpl = null;
            try {
                String src = Files.readString(file, StandardCharsets.UTF_8);
                if (src.contains("/*{{") || src.contains("/*{%") || src.contains("/*{#")) tpl = new Parser(displayName, src, true).parse();
            } catch (java.nio.charset.CharacterCodingException notUtf8) { /* serve as-is */ }
            c = new Cached(mtime, size, tpl);
            staticCache.put(file, c);
        }
        if (c.tpl == null) return null;
        Ctx ctx = new Ctx(model);
        StringBuilder out = new StringBuilder();
        renderTemplate(c.tpl, ctx, out, Map.of(), 0);
        return out.toString();
    }

    /** HTML-escapes text: {@code & < > " '}. */
    public static String escape(String s) {
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '&' -> b.append("&amp;");
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '"' -> b.append("&quot;");
                case '\'' -> b.append("&#39;");
                default -> b.append(ch);
            }
        }
        return b.toString();
    }

    // ------------------------------------------------------------------ loading and rendering

    private Tpl load(String name) {
        Path p = root.resolve(name).normalize();
        if (!p.startsWith(root)) throw new TemplateException("Template outside the template folder: " + name);
        try {
            long mtime = Files.getLastModifiedTime(p).toMillis(), size = Files.size(p);
            Cached c = cache.get(p);
            if (c == null || c.mtime != mtime || c.size != size) {
                c = new Cached(mtime, size, new Parser(name, Files.readString(p, StandardCharsets.UTF_8)).parse());
                cache.put(p, c);
            }
            return c.tpl;
        } catch (java.nio.file.NoSuchFileException e) {
            throw new TemplateException("Template not found: " + p);
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    private void renderTemplate(Tpl t, Ctx c, StringBuilder out, Map<String, Block> overrides, int depth) {
        if (depth > 50) throw new TemplateException(t.name + ": templates nested deeper than 50 levels (recursive include/extends?)");
        if (t.parent != null) {
            Object parentName = t.parent.eval(c);
            Map<String, Block> merged = new HashMap<>(t.blocks);
            merged.putAll(overrides); // the most-derived template wins
            renderTemplate(load(String.valueOf(parentName)), c, out, merged, depth + 1);
            return;
        }
        c.overrides.push(overrides);
        c.depth = depth;
        try { for (Node n : t.nodes) n.render(c, out); }
        finally { c.overrides.pop(); }
    }

    private final class Ctx {
        final Deque<Map<String, Object>> scopes = new ArrayDeque<>();
        final Deque<Map<String, Block>> overrides = new ArrayDeque<>();
        int depth;
        Ctx(Map<String, ?> model) { scopes.push(model == null ? new HashMap<>() : new HashMap<>(model)); }
        Object lookup(String name) {
            for (Map<String, Object> s : scopes) if (s.containsKey(name)) return s.get(name);
            return globals.get(name);
        }
    }

    // ------------------------------------------------------------------ template tree

    private record Tpl(String name, List<Node> nodes, Expr parent, Map<String, Block> blocks) {}
    private record Block(String name, List<Node> body) {}

    private interface Node { void render(Ctx c, StringBuilder out); }
    private interface Expr { Object eval(Ctx c); }

    private static void renderAll(List<Node> nodes, Ctx c, StringBuilder out) { for (Node n : nodes) n.render(c, out); }

    private static TemplateException error(String where, RuntimeException e) {
        if (e instanceof TemplateException te && te.getMessage().matches("^\\S+:\\d+: .*")) return te;
        return new TemplateException(where + ": " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()), e);
    }

    // ------------------------------------------------------------------ parser

    private enum TokType { TEXT, OUT, JSOUT, TAG }
    private record Tok(TokType type, String text, int line) {}

    private final class Parser {
        final String name, src;
        final List<Tok> toks = new ArrayList<>();
        final Map<String, Block> blocks = new LinkedHashMap<>();
        final boolean js; // .js/.mjs/.json: {{ x }} prints a JavaScript value (JSON) instead of escaped HTML
        final boolean commentOnly; // only /*{{ }}*/ and /*{% %}*/ are tags; plain {{ }} is text (static files, third-party code)
        Expr parent;
        int pos;

        Parser(String name, String src) { this(name, src, false); }

        Parser(String name, String src, boolean commentOnly) {
            this.name = name; this.src = src; this.commentOnly = commentOnly;
            String lower = name.toLowerCase(Locale.ROOT);
            this.js = lower.endsWith(".js") || lower.endsWith(".mjs") || lower.endsWith(".json");
        }

        Tpl parse() {
            tokenize();
            List<Node> nodes = body(Set.of());
            return new Tpl(name, nodes, parent, Map.copyOf(blocks));
        }

        TemplateException err(int line, String msg) { return new TemplateException(name + ":" + line + ": " + msg); }

        void tokenize() {
            int p = 0, n = src.length(), line = 1, lineAt = 0;
            while (p < n) {
                int i = p;
                char kind = 0;
                while ((i = src.indexOf('{', i)) >= 0 && i + 1 < n) {
                    kind = src.charAt(i + 1);
                    if (kind == '{' || kind == '%' || kind == '#') {
                        if (!commentOnly) break;
                        String cl = kind == '{' ? "}}" : kind == '%' ? "%}" : "#}";
                        int e = src.indexOf(cl, i + 2);
                        if (i >= p + 2 && src.startsWith("/*", i - 2) && e >= 0 && src.startsWith("*/", e + 2)) break;
                    }
                    i++;
                }
                if (i < 0 || i + 1 >= n) { toks.add(new Tok(TokType.TEXT, src.substring(p), line)); break; }
                line += count(src, lineAt, i); lineAt = i;
                String close = kind == '{' ? "}}" : kind == '%' ? "%}" : "#}";
                int end = src.indexOf(close, i + 2);
                if (end < 0) throw err(line, "unclosed " + src.substring(i, i + 2));
                String inner = src.substring(i + 2, end).trim();
                // Comment form /*{{ x }}*/ and /*{% tag %}*/ keeps JavaScript source valid before rendering
                boolean natural = i >= p + 2 && src.startsWith("/*", i - 2) && src.startsWith("*/", end + 2);
                int tagStart = natural ? i - 2 : i, tagEnd = natural ? end + 4 : end + 2;
                int textEnd = tagStart, next = tagEnd;
                if (natural && kind == '{') next = skipPlaceholder(src, tagEnd); // drop the placeholder literal: /*{{ x }}*/ null
                boolean producesOutput = kind == '{' || kind == '%' && firstWord(inner).equals("include");
                if (!producesOutput) { // a tag alone on its line removes the whole line
                    int ls = src.lastIndexOf('\n', tagStart - 1) + 1;
                    int le = src.indexOf('\n', tagEnd);
                    if (le < 0) le = n;
                    if (ls >= p && blank(src, ls, tagStart) && blank(src, tagEnd, le)) { textEnd = ls; next = le < n ? le + 1 : n; }
                }
                if (textEnd > p) toks.add(new Tok(TokType.TEXT, src.substring(p, textEnd), line));
                if (kind == '%' && inner.equals("raw")) { // {% raw %}...{% endraw %}: output literally, no tags inside
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\{%\\s*endraw\\s*%}").matcher(src);
                    if (!m.find(next)) throw err(line, "missing {% endraw %}");
                    toks.add(new Tok(TokType.TEXT, src.substring(next, m.start()), line));
                    next = m.end();
                } else if (kind != '#') toks.add(new Tok(kind == '%' ? TokType.TAG : natural || js ? TokType.JSOUT : TokType.OUT, inner, line));
                line += count(src, lineAt, next); lineAt = next;
                p = next;
            }
        }

        List<Node> body(Set<String> ends) {
            List<Node> nodes = new ArrayList<>();
            while (pos < toks.size()) {
                Tok t = toks.get(pos);
                switch (t.type) {
                    case TEXT -> { String s = t.text; nodes.add((c, out) -> out.append(s)); pos++; }
                    case OUT, JSOUT -> {
                        Expr e = expr(t.text, t.line);
                        String where = name + ":" + t.line;
                        boolean asJs = t.type == TokType.JSOUT;
                        nodes.add((c, out) -> {
                            try { out.append(asJs ? printJs(e.eval(c)) : print(e.eval(c))); } catch (RuntimeException ex) { throw error(where, ex); }
                        });
                        pos++;
                    }
                    case TAG -> {
                        String word = firstWord(t.text), rest = t.text.substring(word.length()).trim();
                        if (ends.contains(word)) return nodes;
                        pos++;
                        nodes.add(tag(word, rest, t));
                    }
                }
            }
            if (!ends.isEmpty()) throw err(toks.isEmpty() ? 1 : toks.get(toks.size() - 1).line, "missing {% " + ends.stream().filter(x -> x.startsWith("end")).findFirst().orElse("end") + " %}");
            return nodes;
        }

        Node tag(String word, String rest, Tok t) {
            String where = name + ":" + t.line;
            switch (word) {
                case "if" -> {
                    List<Expr> conds = new ArrayList<>();
                    List<List<Node>> bodies = new ArrayList<>();
                    conds.add(expr(rest, t.line));
                    bodies.add(body(Set.of("elif", "else", "endif")));
                    List<Node> elseBody = List.of();
                    while (true) {
                        Tok e = toks.get(pos++);
                        String w = firstWord(e.text);
                        if (w.equals("elif")) { conds.add(expr(e.text.substring(4).trim(), e.line)); bodies.add(body(Set.of("elif", "else", "endif"))); }
                        else if (w.equals("else")) { elseBody = body(Set.of("endif")); pos++; break; }
                        else break; // endif
                    }
                    List<Node> fElse = elseBody;
                    return (c, out) -> {
                        for (int i = 0; i < conds.size(); i++) {
                            boolean hit;
                            try { hit = truthy(conds.get(i).eval(c)); } catch (RuntimeException ex) { throw error(where, ex); }
                            if (hit) { renderAll(bodies.get(i), c, out); return; }
                        }
                        renderAll(fElse, c, out);
                    };
                }
                case "for" -> {
                    int in = indexOfWord(rest, "in");
                    if (in < 0) throw err(t.line, "expected {% for x in items %}");
                    String[] vars = rest.substring(0, in).split(",");
                    if (vars.length > 2) throw err(t.line, "at most two loop variables");
                    String v1 = vars[0].trim(), v2 = vars.length == 2 ? vars[1].trim() : null;
                    if (!v1.matches("[A-Za-z_]\\w*") || v2 != null && !v2.matches("[A-Za-z_]\\w*")) throw err(t.line, "invalid loop variable");
                    Expr seq = expr(rest.substring(in + 2).trim(), t.line);
                    List<Node> loopBody = body(Set.of("else", "endfor"));
                    List<Node> elseBody = List.of();
                    if (firstWord(toks.get(pos++).text).equals("else")) { elseBody = body(Set.of("endfor")); pos++; }
                    List<Node> fElse = elseBody;
                    return (c, out) -> {
                        List<Object[]> items;
                        try { items = iterate(seq.eval(c), v2 != null); } catch (RuntimeException ex) { throw error(where, ex); }
                        if (items.isEmpty()) { renderAll(fElse, c, out); return; }
                        Map<String, Object> scope = new HashMap<>();
                        c.scopes.push(scope);
                        try {
                            for (int i = 0; i < items.size(); i++) {
                                Object[] it = items.get(i);
                                scope.put(v1, it[0]);
                                if (v2 != null) scope.put(v2, it[1]);
                                scope.put("loop", Map.of("index", i + 1, "index0", i, "first", i == 0, "last", i == items.size() - 1, "length", items.size()));
                                renderAll(loopBody, c, out);
                            }
                        } finally { c.scopes.pop(); }
                    };
                }
                case "set" -> {
                    int eq = rest.indexOf('=');
                    String var = eq < 0 ? "" : rest.substring(0, eq).trim();
                    if (!var.matches("[A-Za-z_]\\w*")) throw err(t.line, "expected {% set name = value %}");
                    Expr e = expr(rest.substring(eq + 1).trim(), t.line);
                    return (c, out) -> {
                        try { c.scopes.peek().put(var, e.eval(c)); } catch (RuntimeException ex) { throw error(where, ex); }
                    };
                }
                case "include" -> {
                    Expr e = expr(rest, t.line);
                    return (c, out) -> {
                        String file;
                        try { file = String.valueOf(e.eval(c)); } catch (RuntimeException ex) { throw error(where, ex); }
                        int d = c.depth;
                        Tpl inc;
                        try { inc = load(file); } catch (RuntimeException ex) { throw error(where, ex); }
                        renderTemplate(inc, c, out, Map.of(), d + 1);
                        c.depth = d;
                    };
                }
                case "extends" -> {
                    if (parent != null) throw err(t.line, "only one {% extends %} per template");
                    parent = expr(rest, t.line);
                    return (c, out) -> {};
                }
                case "block" -> {
                    String bname = rest.trim();
                    if (!bname.matches("[A-Za-z_]\\w*")) throw err(t.line, "expected {% block name %}");
                    if (blocks.containsKey(bname)) throw err(t.line, "block '" + bname + "' defined twice");
                    List<Node> b = body(Set.of("endblock"));
                    pos++;
                    Block block = new Block(bname, b);
                    blocks.put(bname, block);
                    return (c, out) -> {
                        Map<String, Block> ov = c.overrides.isEmpty() ? Map.of() : c.overrides.peek();
                        renderAll(ov.getOrDefault(bname, block).body, c, out);
                    };
                }
                default -> throw err(t.line, "unknown or unexpected tag {% " + word + " %}");
            }
        }

        Expr expr(String s, int line) {
            if (s.isEmpty()) throw err(line, "empty expression");
            ExprParser p = new ExprParser(s, name, line);
            Expr e = p.or();
            p.expectEnd();
            return e;
        }
    }

    private static final java.util.regex.Pattern PLACEHOLDER = java.util.regex.Pattern.compile(
        "[ \t]*(?:\"(?:[^\"\\\\\n]|\\\\.)*\"|'(?:[^'\\\\\n]|\\\\.)*'|`[^`$]*`|-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?"
        + "|(?:true|false|null|undefined)\\b|\\[\\s*]|\\{\\s*})");

    /** After /*{{ x }}*&#47;: skips one placeholder literal ("str", 'str', 0, true, null, [], {}) if present. */
    private static int skipPlaceholder(String s, int from) {
        java.util.regex.Matcher m = PLACEHOLDER.matcher(s).region(from, s.length());
        return m.lookingAt() ? m.end() : from;
    }

    private static int count(String s, int from, int to) {
        int n = 0;
        for (int i = from; i < to; i++) if (s.charAt(i) == '\n') n++;
        return n;
    }

    private static boolean blank(String s, int from, int to) {
        for (int i = from; i < to; i++) { char ch = s.charAt(i); if (ch != ' ' && ch != '\t' && ch != '\r') return false; }
        return true;
    }

    private static String firstWord(String s) {
        int i = 0;
        while (i < s.length() && !Character.isWhitespace(s.charAt(i))) i++;
        return s.substring(0, i);
    }

    private static int indexOfWord(String s, String w) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\b" + w + "\\b").matcher(s);
        return m.find() ? m.start() : -1;
    }

    // ------------------------------------------------------------------ expressions

    private final class ExprParser {
        final List<String> t = new ArrayList<>(); // tokens; strings keep their quote prefix ', numbers start with a digit
        final String where;
        int i;

        ExprParser(String s, String name, int line) {
            where = name + ":" + line;
            int p = 0;
            while (p < s.length()) {
                char ch = s.charAt(p);
                if (Character.isWhitespace(ch)) { p++; continue; }
                if (Character.isLetter(ch) || ch == '_') {
                    int st = p;
                    while (p < s.length() && (Character.isLetterOrDigit(s.charAt(p)) || s.charAt(p) == '_')) p++;
                    t.add(s.substring(st, p));
                } else if (Character.isDigit(ch)) {
                    int st = p;
                    while (p < s.length() && Character.isDigit(s.charAt(p))) p++;
                    if (p + 1 < s.length() && s.charAt(p) == '.' && Character.isDigit(s.charAt(p + 1))) { p++; while (p < s.length() && Character.isDigit(s.charAt(p))) p++; }
                    t.add(s.substring(st, p));
                } else if (ch == '"' || ch == '\'') {
                    StringBuilder b = new StringBuilder("'");
                    p++;
                    while (true) {
                        if (p >= s.length()) throw new TemplateException(where + ": unclosed string");
                        char d = s.charAt(p++);
                        if (d == ch) break;
                        if (d == '\\' && p < s.length()) {
                            char e = s.charAt(p++);
                            b.append(switch (e) { case 'n' -> '\n'; case 't' -> '\t'; default -> e; });
                        } else b.append(d);
                    }
                    t.add(b.toString());
                } else {
                    String two = p + 1 < s.length() ? s.substring(p, p + 2) : "";
                    if (two.equals("==") || two.equals("!=") || two.equals("<=") || two.equals(">=")) { t.add(two); p += 2; }
                    else if ("+-*/%()[].,|<>".indexOf(ch) >= 0) { t.add(String.valueOf(ch)); p++; }
                    else throw new TemplateException(where + ": unexpected character '" + ch + "' in expression");
                }
            }
        }

        TemplateException err(String msg) { return new TemplateException(where + ": " + msg); }
        String peek() { return i < t.size() ? t.get(i) : ""; }
        boolean accept(String s) { if (peek().equals(s) && !isString(i)) { i++; return true; } return false; }
        boolean isString(int k) { return k < t.size() && t.get(k).startsWith("'"); }
        void expect(String s) { if (!accept(s)) throw err("expected '" + s + "' but found '" + (peek().isEmpty() ? "end" : display(peek())) + "'"); }
        void expectEnd() { if (i < t.size()) throw err("unexpected '" + display(peek()) + "'"); }
        String display(String tok) { return tok.startsWith("'") ? "\"" + tok.substring(1) + "\"" : tok; }

        Expr or() {
            Expr l = and();
            while (accept("or")) { Expr a = l, b = and(); l = c -> truthy(a.eval(c)) || truthy(b.eval(c)); }
            return l;
        }

        Expr and() {
            Expr l = not();
            while (accept("and")) { Expr a = l, b = not(); l = c -> truthy(a.eval(c)) && truthy(b.eval(c)); }
            return l;
        }

        Expr not() {
            if (accept("not")) { Expr e = not(); return c -> !truthy(e.eval(c)); }
            return cmp();
        }

        Expr cmp() {
            Expr l = add();
            String op = peek();
            boolean notIn = op.equals("not") && i + 1 < t.size() && t.get(i + 1).equals("in");
            if (notIn) i += 2;
            else if (List.of("==", "!=", "<", ">", "<=", ">=", "in").contains(op) && !isString(i)) i++;
            else return l;
            Expr a = l, b = add();
            String o = notIn ? "not in" : op;
            return c -> {
                Object x = a.eval(c), y = b.eval(c);
                return switch (o) {
                    case "==" -> eq(x, y);
                    case "!=" -> !eq(x, y);
                    // ordering with a missing value is false (like SQL), so {% if user.score > 10 %} works without a user
                    case "<" -> x != null && y != null && compare(x, y) < 0;
                    case ">" -> x != null && y != null && compare(x, y) > 0;
                    case "<=" -> x != null && y != null && compare(x, y) <= 0;
                    case ">=" -> x != null && y != null && compare(x, y) >= 0;
                    case "in" -> contains(y, x);
                    default -> !contains(y, x);
                };
            };
        }

        Expr add() {
            Expr l = mul();
            while (peek().equals("+") || peek().equals("-")) { String op = t.get(i++); Expr a = l, b = mul(); l = c -> arith(op, a.eval(c), b.eval(c)); }
            return l;
        }

        Expr mul() {
            Expr l = unary();
            while (peek().equals("*") || peek().equals("/") || peek().equals("%")) { String op = t.get(i++); Expr a = l, b = unary(); l = c -> arith(op, a.eval(c), b.eval(c)); }
            return l;
        }

        Expr unary() {
            if (accept("-")) { Expr e = unary(); return c -> arith("-", 0L, e.eval(c)); }
            Expr e = postfix();
            while (accept("|")) {
                String fname = peek();
                if (fname.isEmpty() || !Character.isLetter(fname.charAt(0)) || isString(i)) throw err("expected filter name after |");
                i++;
                List<Expr> args = accept("(") ? args(")") : List.of();
                Expr in = e;
                e = c -> {
                    Filter f = filters.get(fname);
                    if (f == null) throw new TemplateException("unknown filter '" + fname + "'");
                    List<Object> vals = new ArrayList<>();
                    for (Expr a : args) vals.add(a.eval(c));
                    return f.apply(in.eval(c), vals);
                };
            }
            return e;
        }

        List<Expr> args(String close) {
            List<Expr> l = new ArrayList<>();
            if (accept(close)) return l;
            do l.add(or()); while (accept(","));
            expect(close);
            return l;
        }

        Expr postfix() {
            Expr e = primary();
            while (true) {
                if (accept(".")) {
                    String n = peek();
                    if (n.isEmpty() || isString(i) || !(Character.isLetter(n.charAt(0)) || n.charAt(0) == '_' || Character.isDigit(n.charAt(0)))) throw err("expected name after '.'");
                    i++;
                    Expr o = e;
                    e = Character.isDigit(n.charAt(0)) ? c -> index(o.eval(c), Long.parseLong(n)) : c -> prop(o.eval(c), n);
                } else if (accept("[")) {
                    Expr o = e, k = or();
                    expect("]");
                    e = c -> index(o.eval(c), k.eval(c));
                } else return e;
            }
        }

        Expr primary() {
            String tok = peek();
            if (tok.isEmpty()) throw err("unexpected end of expression");
            i++;
            if (tok.startsWith("'")) { String v = tok.substring(1); return c -> v; }
            if (Character.isDigit(tok.charAt(0))) {
                Object v = tok.contains(".") ? (Object) Double.parseDouble(tok) : (Object) Long.parseLong(tok);
                return c -> v;
            }
            switch (tok) {
                case "(" -> { Expr e = or(); expect(")"); return e; }
                case "[" -> { List<Expr> items = args("]"); return c -> { List<Object> l = new ArrayList<>(); for (Expr x : items) l.add(x.eval(c)); return l; }; }
                case "true" -> { return c -> Boolean.TRUE; }
                case "false" -> { return c -> Boolean.FALSE; }
                case "null", "none" -> { return c -> null; }
                default -> {}
            }
            if (!Character.isLetter(tok.charAt(0)) && tok.charAt(0) != '_') throw err("unexpected '" + tok + "'");
            if (accept("(")) {
                List<Expr> args = args(")");
                return c -> {
                    Function<List<Object>, Object> f = functions.get(tok);
                    if (f == null) throw new TemplateException("unknown function '" + tok + "'");
                    List<Object> vals = new ArrayList<>();
                    for (Expr a : args) vals.add(a.eval(c));
                    return f.apply(vals);
                };
            }
            return c -> c.lookup(tok);
        }
    }

    // ------------------------------------------------------------------ values

    private static String print(Object v) {
        if (v == null) return "";
        if (v instanceof SafeHtml s) return s.html;
        return escape(str(v));
    }

    /** A JavaScript value: JSON, safe inside <script> (no </script> or HTML comment break-out). SafeHtml is printed as is. */
    private static String printJs(Object v) {
        if (v instanceof SafeHtml s) return s.html;
        return jsSafe(Json.stringify(v));
    }

    private static String jsSafe(String json) {
        return json.replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026")
            .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
    }

    /** Plain string form of a value (no escaping). Whole doubles print without ".0". */
    static String str(Object v) {
        if (v == null) return "";
        if ((v instanceof Double || v instanceof Float)) {
            double d = ((Number) v).doubleValue();
            if (!Double.isInfinite(d) && d == Math.rint(d) && Math.abs(d) < 1e15) return String.valueOf((long) d);
        }
        return v.toString();
    }

    static boolean truthy(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.doubleValue() != 0;
        if (v instanceof CharSequence || v instanceof SafeHtml) return !v.toString().isEmpty();
        if (v instanceof Collection<?> c) return !c.isEmpty();
        if (v instanceof Map<?, ?> m) return !m.isEmpty();
        if (v.getClass().isArray()) return Array.getLength(v) > 0;
        return true;
    }

    private static boolean integral(Object o) { return o instanceof Long || o instanceof Integer || o instanceof Short || o instanceof Byte; }

    private static boolean eq(Object a, Object b) {
        if (a instanceof Number x && b instanceof Number y) return compareNumbers(x, y) == 0;
        if (a instanceof SafeHtml || b instanceof SafeHtml) return Objects.equals(String.valueOf(a), String.valueOf(b));
        if (a instanceof Character || b instanceof Character) return Objects.equals(String.valueOf(a), String.valueOf(b));
        if (a instanceof Enum<?> e && b instanceof CharSequence s) return e.name().equals(s.toString());
        if (b instanceof Enum<?> e && a instanceof CharSequence s) return e.name().equals(s.toString());
        return Objects.equals(a, b);
    }

    private static int compareNumbers(Number x, Number y) {
        if (integral(x) && integral(y)) return Long.compare(x.longValue(), y.longValue());
        return Double.compare(x.doubleValue(), y.doubleValue());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static int compare(Object a, Object b) {
        if (a instanceof Number x && b instanceof Number y) return compareNumbers(x, y);
        if (a instanceof Comparable ca && b != null && a.getClass() == b.getClass()) return ca.compareTo(b);
        if ((a instanceof CharSequence || a instanceof SafeHtml) && (b instanceof CharSequence || b instanceof SafeHtml)) return a.toString().compareTo(b.toString());
        throw new TemplateException("cannot compare " + typeName(a) + " with " + typeName(b));
    }

    private static boolean contains(Object container, Object item) {
        if (container == null) return false;
        if (container instanceof Map<?, ?> m) return m.containsKey(item);
        if (container instanceof CharSequence || container instanceof SafeHtml) return container.toString().contains(String.valueOf(item));
        for (Object[] it : iterate(container, false)) if (eq(it[0], item)) return true;
        return false;
    }

    private static Object arith(String op, Object a, Object b) {
        if (op.equals("+") && (a instanceof CharSequence || b instanceof CharSequence || a instanceof SafeHtml || b instanceof SafeHtml || a instanceof Character || b instanceof Character))
            return str(a) + str(b);
        if (op.equals("+") && a instanceof Collection<?> x && b instanceof Collection<?> y) { List<Object> l = new ArrayList<>(x); l.addAll(y); return l; }
        if (!(a instanceof Number x) || !(b instanceof Number y)) throw new TemplateException("cannot apply '" + op + "' to " + typeName(a) + " and " + typeName(b));
        if (integral(x) && integral(y)) {
            long p = x.longValue(), q = y.longValue();
            switch (op) {
                case "+": return p + q;
                case "-": return p - q;
                case "*": return p * q;
                case "%": if (q == 0) throw new TemplateException("modulo by zero"); return p % q;
                default:
                    if (q == 0) throw new TemplateException("division by zero");
                    return p % q == 0 ? (Object) (p / q) : (Object) ((double) p / q);
            }
        }
        double p = x.doubleValue(), q = y.doubleValue();
        return switch (op) { case "+" -> p + q; case "-" -> p - q; case "*" -> p * q; case "%" -> p % q; default -> p / q; };
    }

    private static String typeName(Object o) { return o == null ? "null" : o.getClass().getSimpleName(); }

    /** Items of a list/array/iterable, or [key, value] pairs of a map (keys only if !pairs). */
    private static List<Object[]> iterate(Object v, boolean pairs) {
        List<Object[]> out = new ArrayList<>();
        if (v == null) return out;
        if (v instanceof Map<?, ?> m) { for (Map.Entry<?, ?> e : m.entrySet()) out.add(new Object[]{e.getKey(), e.getValue()}); return out; }
        if (pairs) throw new TemplateException("two loop variables need a map, got " + typeName(v));
        if (v instanceof Iterable<?> it) { for (Object o : it) out.add(new Object[]{o}); return out; }
        if (v.getClass().isArray()) { for (int k = 0, n = Array.getLength(v); k < n; k++) out.add(new Object[]{Array.get(v, k)}); return out; }
        if (v instanceof CharSequence s) { s.chars().forEach(ch -> out.add(new Object[]{String.valueOf((char) ch)})); return out; }
        throw new TemplateException("cannot loop over " + typeName(v));
    }

    private static Object index(Object o, Object key) {
        if (o == null) return null;
        if (o instanceof Map<?, ?> m) {
            if (m.containsKey(key)) return m.get(key);
            if (key instanceof Number) return m.get(String.valueOf(key));
            return null;
        }
        if (key instanceof Number n && (o instanceof List<?> || o.getClass().isArray())) {
            int size = o instanceof List<?> l ? l.size() : Array.getLength(o);
            int k = n.intValue();
            if (k < 0) k += size;
            if (k < 0 || k >= size) return null;
            return o instanceof List<?> l ? l.get(k) : Array.get(o, k);
        }
        return prop(o, String.valueOf(key));
    }

    private record Accessor(Method method, Field field) {
        Object get(Object o) {
            try { return method != null ? method.invoke(o) : field.get(o); }
            catch (ReflectiveOperationException e) { throw new TemplateException("cannot read property: " + e, e); }
        }
    }

    private static final Map<Class<?>, Map<String, Optional<Accessor>>> ACCESSORS = new ConcurrentHashMap<>();

    /** obj.name: Map key, record component / name(), getName(), isName(), or public field. Null-safe. */
    private static Object prop(Object o, String name) {
        if (o == null) return null;
        if (o instanceof Map<?, ?> m) return m.get(name);
        if (name.equals("class") || name.equals("getClass")) throw new TemplateException("property 'class' is not accessible");
        Optional<Accessor> a = ACCESSORS.computeIfAbsent(o.getClass(), k -> new ConcurrentHashMap<>())
            .computeIfAbsent(name, n -> Optional.ofNullable(findAccessor(o.getClass(), n)));
        if (a.isEmpty()) throw new TemplateException("no property '" + name + "' on " + o.getClass().getSimpleName());
        return a.get().get(o);
    }

    private static Accessor findAccessor(Class<?> c, String name) {
        String cap = Character.toUpperCase(name.charAt(0)) + name.substring(1);
        for (String m : new String[]{name, "get" + cap, "is" + cap}) {
            Method found = publicMethod(c, m);
            if (found != null) return new Accessor(found, null);
        }
        try {
            Field f = c.getField(name);
            if (!Modifier.isStatic(f.getModifiers()) && (Modifier.isPublic(f.getDeclaringClass().getModifiers()) || f.trySetAccessible())) return new Accessor(null, f);
        } catch (NoSuchFieldException ignored) {}
        return null;
    }

    /** Finds a no-arg instance method callable from here: via a public class/interface if possible (JDK internals), else made accessible. */
    private static Method publicMethod(Class<?> c, String name) {
        Deque<Class<?>> todo = new ArrayDeque<>(List.of(c));
        Set<Class<?>> seen = new HashSet<>();
        while (!todo.isEmpty()) {
            Class<?> k = todo.poll();
            if (!seen.add(k)) continue;
            if (Modifier.isPublic(k.getModifiers())) {
                try {
                    Method m = k.getMethod(name);
                    if (!Modifier.isStatic(m.getModifiers()) && m.getReturnType() != void.class) return m;
                } catch (NoSuchMethodException ignored) {}
            }
            if (k.getSuperclass() != null) todo.add(k.getSuperclass());
            todo.addAll(List.of(k.getInterfaces()));
        }
        try { // non-public user classes, e.g. a record declared inside a method
            Method m = c.getMethod(name);
            if (!Modifier.isStatic(m.getModifiers()) && m.getReturnType() != void.class && m.trySetAccessible()) return m;
        } catch (NoSuchMethodException ignored) {}
        try {
            Method m = c.getDeclaredMethod(name);
            if (!Modifier.isStatic(m.getModifiers()) && m.getReturnType() != void.class && m.trySetAccessible()) return m;
        } catch (NoSuchMethodException ignored) {}
        return null;
    }

    // ------------------------------------------------------------------ built-in filters and functions

    private static Object arg(List<Object> args, int k, Object dflt) { return args.size() > k ? args.get(k) : dflt; }

    private void builtins() {
        filter("upper", (v, a) -> str(v).toUpperCase(Locale.ROOT));
        filter("lower", (v, a) -> str(v).toLowerCase(Locale.ROOT));
        filter("capitalize", (v, a) -> { String s = str(v); return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1).toLowerCase(Locale.ROOT); });
        filter("trim", (v, a) -> str(v).trim());
        filter("length", (v, a) -> {
            if (v == null) return 0;
            if (v instanceof Collection<?> c) return c.size();
            if (v instanceof Map<?, ?> m) return m.size();
            if (v.getClass().isArray()) return Array.getLength(v);
            return str(v).length();
        });
        filter("default", (v, a) -> v == null || v instanceof CharSequence s && s.isEmpty() ? arg(a, 0, "") : v);
        filter("join", (v, a) -> {
            StringJoiner j = new StringJoiner(str(arg(a, 0, "")));
            for (Object[] it : iterate(v, false)) j.add(str(it[0]));
            return j.toString();
        });
        filter("first", (v, a) -> { List<Object[]> l = iterate(v, false); return l.isEmpty() ? null : l.get(0)[0]; });
        filter("last", (v, a) -> { List<Object[]> l = iterate(v, false); return l.isEmpty() ? null : l.get(l.size() - 1)[0]; });
        filter("reverse", (v, a) -> {
            if (v instanceof CharSequence s) return new StringBuilder(s).reverse().toString();
            List<Object> l = new ArrayList<>(); for (Object[] it : iterate(v, false)) l.add(it[0]); Collections.reverse(l); return l;
        });
        filter("sort", (v, a) -> {
            List<Object> l = new ArrayList<>(); for (Object[] it : iterate(v, false)) l.add(it[0]);
            Object key = arg(a, 0, null);
            l.sort((x, y) -> key == null ? compare(x, y) : compare(prop(x, str(key)), prop(y, str(key))));
            return l;
        });
        filter("round", (v, a) -> {
            int places = ((Number) arg(a, 0, 0L)).intValue();
            double d = v == null ? 0 : ((Number) v).doubleValue();
            return java.math.BigDecimal.valueOf(d).setScale(places, java.math.RoundingMode.HALF_UP).doubleValue();
        });
        filter("replace", (v, a) -> str(v).replace(str(arg(a, 0, "")), str(arg(a, 1, ""))));
        filter("truncate", (v, a) -> {
            String s = str(v); int n = ((Number) arg(a, 0, 255L)).intValue();
            return s.length() <= n ? s : s.substring(0, Math.max(0, n - 3)) + "...";
        });
        filter("raw", (v, a) -> v instanceof SafeHtml ? v : new SafeHtml(str(v)));
        filter("safe", (v, a) -> v instanceof SafeHtml ? v : new SafeHtml(str(v)));
        filter("escape", (v, a) -> new SafeHtml(escape(str(v))));
        // JSON that is safe inside <script> and HTML attributes: <, >, &, ' and line separators are \\u-escaped
        filter("json", (v, a) -> new SafeHtml(jsSafe(Json.stringify(v)).replace("'", "\\u0027")));
        filter("urlencode", (v, a) -> java.net.URLEncoder.encode(str(v), StandardCharsets.UTF_8));
        function("range", a -> {
            long start = a.size() > 1 ? ((Number) a.get(0)).longValue() : 0, end = ((Number) a.get(a.size() > 1 ? 1 : 0)).longValue();
            if (end - start > 1_000_000) throw new TemplateException("range too large");
            List<Long> l = new ArrayList<>();
            for (long k = start; k < end; k++) l.add(k);
            return l;
        });
    }
}
