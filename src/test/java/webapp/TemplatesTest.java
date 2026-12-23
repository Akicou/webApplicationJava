package webapp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class TemplatesTest {
    final Templates t = new Templates(".");

    String r(String src, Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return t.renderString(src, m);
    }

    public record User(String name, int age, List<String> tags) {}
    public static class Bean { public String getTitle() { return "bean"; } public boolean isActive() { return true; } public int count = 3; }
    record PrivateRecord(String x) {}

    @Test void variablesAndEscaping() {
        assertEquals("Hi &lt;b&gt;Ann&lt;/b&gt; &amp; &quot;co&quot; &#39;x&#39;", r("Hi {{ name }} {{ amp }}", "name", "<b>Ann</b>", "amp", "& \"co\" 'x'"));
        assertEquals("<b>ok</b>", r("{{ html | raw }}", "html", "<b>ok</b>"));
        assertEquals("", r("{{ missing }}{{ missing.deep.path }}"));
        assertEquals("3 2.5 10 true", r("{{ a }} {{ b }} {{ c }} {{ d }}", "a", 3, "b", 2.5, "c", 10.0, "d", true));
    }

    @Test void propertyAccess() {
        User u = new User("Ann", 31, List.of("a", "b"));
        assertEquals("Ann 31 b 2 3", r("{{ u.name }} {{ u.age }} {{ u.tags[1] }} {{ u.tags.size }} {{ u.name.length }}", "u", u));
        assertEquals("bean true 3", r("{{ b.title }} {{ b.active }} {{ b.count }}", "b", new Bean()));
        assertEquals("x", r("{{ p.x }}", "p", new PrivateRecord("x")));
        assertEquals("1 v z", r("{{ m.a }} {{ m[\"k\"] }} {{ l[-1] }}", "m", Map.of("a", 1, "k", "v"), "l", List.of("y", "z")));
        Templates.TemplateException e = assertThrows(Templates.TemplateException.class, () -> r("line1\n{{ u.nmae }}", "u", u));
        assertTrue(e.getMessage().startsWith("<string>:2: no property 'nmae' on User"), e.getMessage());
    }

    @Test void ifElifElse() {
        String tpl = "{% if n > 10 %}big{% elif n > 5 and not small %}mid{% else %}small{% endif %}";
        assertEquals("big", r(tpl, "n", 11, "small", false));
        assertEquals("mid", r(tpl, "n", 6, "small", false));
        assertEquals("small", r(tpl, "n", 6, "small", true));
        assertEquals("yes", r("{% if 'a' in l and 3 not in l %}yes{% endif %}", "l", List.of("a", "b")));
        assertEquals("empty", r("{% if l %}full{% else %}empty{% endif %}", "l", List.of()));
        assertEquals("no", r("{% if u.score >= 100 %}yes{% else %}no{% endif %}", "u", Map.of()), "missing values compare false");
        assertThrows(Templates.TemplateException.class, () -> r("{% if a > b %}{% endif %}", "a", 1, "b", List.of()));
        assertEquals("new", r("{% if s == 'NEW' %}new{% endif %}", "s", Thread.State.NEW), "enums compare with their name");
    }

    @Test void forLoops() {
        assertEquals("1:a,2:b,3:c.", r("{% for x in xs %}{{ loop.index }}:{{ x }}{% if not loop.last %},{% endif %}{% endfor %}.", "xs", List.of("a", "b", "c")));
        assertEquals("none", r("{% for x in xs %}{{ x }}{% else %}none{% endfor %}", "xs", List.of()));
        assertEquals("a=1;b=2;", r("{% for k, v in m %}{{ k }}={{ v }};{% endfor %}", "m", new LinkedHashMap<>(Map.of("a", 1)) {{ put("b", 2); }}));
        assertEquals("012", r("{% for i in range(3) %}{{ i }}{% endfor %}"));
        assertEquals("x", r("{% for i in xs %}{% set y = i %}{% endfor %}{{ y }}x", "xs", List.of(1)), "set inside a loop stays in the loop");
    }

    @Test void expressionsAndFilters() {
        assertEquals("7 2.5 2 1 ab -3", r("{{ 1 + 2 * 3 }} {{ 5 / 2 }} {{ 4 / 2 }} {{ 7 % 3 }} {{ 'a' + 'b' }} {{ -3 }}"));
        assertEquals("ANN|ann|Ann|3|a, b|none|z|a", r("{{ n | upper }}|{{ n | lower }}|{{ n | capitalize }}|{{ n | length }}|{{ l | join(', ') }}|{{ x | default('none') }}|{{ l2 | sort | last }}|{{ l | first }}",
            "n", "aNN", "l", List.of("a", "b"), "l2", List.of("z", "a")));
        assertEquals("3.14|hello...|b-c", r("{{ 3.14159 | round(2) }}|{{ 'hello world' | truncate(8) }}|{{ 'b c' | replace(' ', '-') }}"));
        assertEquals("{\"a\":\"\\u003c/script\\u003e\"}", r("{{ m | json }}", "m", Map.of("a", "</script>")));
        t.filter("money", (v, a) -> String.format(Locale.ROOT, "%.2f CHF", ((Number) v).doubleValue()));
        t.global("site", "Wordle");
        assertEquals("5.00 CHF Wordle", r("{{ p | money }} {{ site }}", "p", 5));
        assertThrows(Templates.TemplateException.class, () -> r("{{ x | nope }}"));
    }

    @Test void standaloneTagLinesAreRemoved() {
        String src = "<ul>\n  {% for x in xs %}\n  <li>{{ x }}</li>\n  {% endfor %}\n</ul>\n{# comment #}\nend";
        assertEquals("<ul>\n  <li>a</li>\n  <li>b</li>\n</ul>\nend", r(src, "xs", List.of("a", "b")));
        assertEquals("a {% if %} {{ x }} b", r("a {% raw %}{% if %} {{ x }}{% endraw %} b"));
    }

    @Test void syntaxErrorsHaveLineNumbers() {
        assertTrue(assertThrows(Templates.TemplateException.class, () -> r("a\nb\n{% if x %}never closed")).getMessage().contains("missing {% endif %}"));
        assertTrue(assertThrows(Templates.TemplateException.class, () -> r("a\n{% endfor %}")).getMessage().startsWith("<string>:2:"));
        assertTrue(assertThrows(Templates.TemplateException.class, () -> r("{{ 1 + }}")).getMessage().startsWith("<string>:1:"));
        assertTrue(assertThrows(Templates.TemplateException.class, () -> r("{{ x")).getMessage().contains("unclosed"));
    }

    @Test void filesIncludeExtendsAndReload(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("base.html"), "<title>{% block title %}Site{% endblock %}</title>\n{% include \"nav.html\" %}\n<main>{% block content %}{% endblock %}</main>");
        Files.writeString(dir.resolve("nav.html"), "<nav>{{ user | default('guest') }}</nav>");
        Files.writeString(dir.resolve("mid.html"), "{% extends \"base.html\" %}\n{% block title %}Mid{% endblock %}\n{% block content %}mid-content{% endblock %}");
        Files.writeString(dir.resolve("page.html"), "{% extends \"mid.html\" %}\n{% block content %}Hello {{ user }}{% endblock %}");
        Templates ft = new Templates(dir);
        assertEquals("<title>Mid</title>\n<nav>Ann</nav>\n<main>Hello Ann</main>", ft.render("page.html", Map.of("user", "Ann")));
        Files.writeString(dir.resolve("nav.html"), "<nav>changed</nav>");
        Files.setLastModifiedTime(dir.resolve("nav.html"), FileTime.fromMillis(System.currentTimeMillis() + 5000));
        assertTrue(ft.render("page.html", Map.of("user", "Ann")).contains("<nav>changed</nav>"), "edited templates are reloaded");
        assertThrows(Templates.TemplateException.class, () -> ft.render("../outside.html", Map.of()));
        assertTrue(assertThrows(Templates.TemplateException.class, () -> ft.render("nope.html", Map.of())).getMessage().contains("not found"));
        Files.writeString(dir.resolve("loop.html"), "{% include \"loop.html\" %}");
        assertThrows(Templates.TemplateException.class, () -> ft.render("loop.html", Map.of()));
    }
}
