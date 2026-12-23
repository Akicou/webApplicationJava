package webapp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class JsTemplatesTest {
    public record Player(String name, int score) {}

    static final String GAME_JS = """
        // valid JavaScript before AND after rendering
        const player = /*{{ player }}*/ null;
        const words = /*{{ words }}*/ [];
        const title = /*{{ title }}*/ "default title";
        const maxTries = /*{{ tries }}*/ 6;
        const debug = /*{{ debug }}*/ false;
        /*{% if debug %}*/
        console.log("debug on", player);
        /*{% endif %}*/
        /*{% for w in words %}*/
        console.log(/*{{ loop.index }}*/ 0, /*{{ w }}*/ "");
        /*{% endfor %}*/
        const config = { max: /*{{ tries }}*/ 0, name: /*{{ player.name }}*/ "" };
        """;

    @Test void jsFileWithCommentSyntax(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("game.js"), GAME_JS);
        String out = new Templates(dir).render("game.js", Map.of(
            "player", new Player("Ann \"the best\" </script>", 42), "words", List.of("apple", "it's"),
            "title", "Line1\nLine2 \u2028", "tries", 6, "debug", true));
        assertEquals("""
            // valid JavaScript before AND after rendering
            const player = {"name":"Ann \\"the best\\" \\u003c/script\\u003e","score":42};
            const words = ["apple","it's"];
            const title = "Line1\\nLine2 \\u2028";
            const maxTries = 6;
            const debug = true;
            console.log("debug on", player);
            console.log(1, "apple");
            console.log(2, "it's");
            const config = { max: 6, name: "Ann \\"the best\\" \\u003c/script\\u003e" };
            """, out);
        Files.writeString(dir.resolve("rendered.js"), out);
    }

    @Test void plainBracesInJsFilesPrintJsValues(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("data.js"), "const a = {{ name }}; const n = {{ n }}; const l = {{ l }}; const raw = {{ code | raw }};");
        assertEquals("const a = \"O'Neil \\\\ x\"; const n = 2.5; const l = [1,null]; const raw = 1 + 1;",
            new Templates(dir).render("data.js", Map.of("name", "O'Neil \\ x", "n", 2.5, "l", Arrays.asList(1, null), "code", "1 + 1")));
    }

    @Test void inlineScriptInHtmlTemplate() {
        String html = new Templates(".").renderString(
            "<p>{{ name }}</p>\n<script>\n  const name = /*{{ name }}*/ 'x';\n  const same = {{ name | json }};\n</script>", Map.of("name", "<b>\"Ann\"</b>"));
        assertEquals("<p>&lt;b&gt;&quot;Ann&quot;&lt;/b&gt;</p>\n<script>\n  const name = \"\\u003cb\\u003e\\\"Ann\\\"\\u003c/b\\u003e\";\n  const same = \"\\u003cb\\u003e\\\"Ann\\\"\\u003c/b\\u003e\";\n</script>", html);
    }

    @Test void served(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("config.js"), "window.CONFIG = /*{{ cfg }}*/ {};");
        WebServer s = new WebServer().logger(null).templates(dir.toString())
            .get("/config.js", (req, res) -> res.render("config.js", Map.of("cfg", Map.of("ws", "/ws/game"))))
            .start("127.0.0.1", 0);
        try {
            var r = java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + s.port() + "/config.js")).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals("text/javascript; charset=utf-8", r.headers().firstValue("Content-Type").orElse(""));
            assertEquals("window.CONFIG = {\"ws\":\"/ws/game\"};", r.body());
        } finally { s.stop(); }
    }

    @Test void recordsBecomeJsonObjects() {
        assertEquals("{\"name\":\"A\",\"score\":1}", Json.stringify(new Player("A", 1)));
        record Local(List<Integer> xs) {}
        assertEquals("{\"xs\":[1,2]}", Json.stringify(new Local(List.of(1, 2))));
    }
}
