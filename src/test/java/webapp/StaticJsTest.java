package webapp;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class StaticJsTest {
    final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    WebServer server;

    @AfterEach void stop() { if (server != null) server.stop(); }

    HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).build(), HttpResponse.BodyHandlers.ofString());
    }

    Path setup(Path dir) throws Exception {
        Path pub = Files.createDirectories(dir.resolve("public/js"));
        Files.writeString(pub.resolve("game.js"), """
            const user = /*{{ user }}*/ null;
            const words = /*{{ words }}*/ [];
            const site = /*{{ site }}*/ "";
            const path = /*{{ request.path }}*/ "";
            /*{% if user %}*/
            console.log("hi", user.name);
            /*{% endif %}*/
            const vueTemplate = "<p>{{ message }}</p>";   // plain braces stay untouched
            """);
        Files.writeString(pub.resolve("vendor.js"), "var t='{{ x }}';function f(){return {a:{b:1}}}/* {{ not a tag }} */");
        Files.write(pub.resolve("latin1.js"), "var s='\u00e9 /*{{ x }}*/';".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        return dir.resolve("public");
    }

    @Test void rendersCommentTagsWithMiddlewareVariables(@TempDir Path dir) throws Exception {
        Path pub = setup(dir);
        server = new WebServer().logger(null).staticFiles(pub.toString()).renderStaticJs(true)
            .use((req, res, next) -> { req.attr("user", Map.of("name", "Ann")); next.run(); })
            .use("/js/game.js", (req, res, next) -> { req.attr("words", List.of("apple", "house")); next.run(); })
            .start("127.0.0.1", 0);
        server.templates().global("site", "Wordle");
        HttpResponse<String> r = get("/js/game.js");
        assertEquals(200, r.statusCode());
        assertEquals("text/javascript; charset=utf-8", r.headers().firstValue("Content-Type").orElse(""));
        assertEquals("""
            const user = {"name":"Ann"};
            const words = ["apple","house"];
            const site = "Wordle";
            const path = "/js/game.js";
            console.log("hi", user.name);
            const vueTemplate = "<p>{{ message }}</p>";   // plain braces stay untouched
            """, r.body());
        assertTrue(r.headers().firstValue("ETag").isEmpty(), "personalised output must not be cached by ETag");
        assertEquals("no-cache", r.headers().firstValue("Cache-Control").orElse(""));

        HttpResponse<String> vendor = get("/js/vendor.js");
        assertEquals("var t='{{ x }}';function f(){return {a:{b:1}}}/* {{ not a tag }} */", vendor.body(), "files without comment tags are served unchanged");
        assertTrue(vendor.headers().firstValue("ETag").isPresent(), "unchanged files keep normal caching");
        assertEquals(200, get("/js/latin1.js").statusCode(), "non-UTF-8 files are served as-is");
    }

    @Test void offByDefault(@TempDir Path dir) throws Exception {
        Path pub = setup(dir);
        server = new WebServer().logger(null).staticFiles(pub.toString()).start("127.0.0.1", 0);
        assertTrue(get("/js/game.js").body().startsWith("const user = /*{{ user }}*/ null;"));
    }

    @Test void templateErrorsAre500WithLocation(@TempDir Path dir) throws Exception {
        Path pub = Files.createDirectories(dir.resolve("public"));
        Files.writeString(pub.resolve("bad.js"), "const a = 1;\nconst b = /*{{ 1 + }}*/ 0;");
        server = new WebServer().logger(null).staticFiles(pub.toString()).renderStaticJs(true).start("127.0.0.1", 0);
        PrintStream old = System.err;
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        System.setErr(new PrintStream(err, true));
        try { assertEquals(500, get("/bad.js").statusCode()); } finally { System.setErr(old); }
        assertTrue(err.toString().contains("bad.js:2:"), err.toString());
    }
}
