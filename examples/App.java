import webapp.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * Runnable cookbook. Compile and run with the -all jar:
 *   javac -cp webapp-x-all.jar App.java && java -cp webapp-x-all.jar:. App      (Windows: use ; instead of :)
 * Run it from the examples/ folder so views/ is found.
 */
public class App {
    public static void main(String[] args) throws Exception {
        Db db = Db.connect("jdbc:sqlite:app.db");
        db.update("CREATE TABLE IF NOT EXISTS todos (id INTEGER PRIMARY KEY AUTOINCREMENT, title VARCHAR(200) NOT NULL, done BOOLEAN NOT NULL DEFAULT 0)");

        WebServer server = new WebServer().staticFiles("public").templates("views");

        // ---------- Middleware: runs before every route; call next.run() to continue ----------

        // Timing: code after next.run() runs once the handler is done
        server.use((req, res, next) -> {
            long start = System.nanoTime();
            next.run();
            res.header("X-Response-Time", (System.nanoTime() - start) / 1_000_000 + "ms");
        });

        // "Logged-in user" from a cookie, available to every handler (req.attr) and template ({{ user.name }})
        server.use((req, res, next) -> {
            if ("abc123".equals(req.cookie("session"))) req.attr("user", Map.of("name", "Ann"));
            next.run();
        });

        // Protect everything under /admin; not calling next.run() stops the request
        server.use("/admin", (req, res, next) -> {
            if (req.attr("user") == null) { res.status(401).send("log in first"); return; }
            next.run();
        });

        // ---------- Templates (views/ folder): HTML and JavaScript ----------

        server.get("/", (req, res) -> res.render("todos.html", Map.of("todos", db.query("SELECT * FROM todos ORDER BY id"))));
        server.get("/app.js", (req, res) -> res.render("app.js", Map.of("count", db.scalar("SELECT COUNT(*) FROM todos"))));

        // ---------- Reading JSON request bodies ----------

        // POST {"name":"Ann","age":31,"tags":["a","b"],"address":{"city":"Bern"}}
        server.post("/json/object", (req, res) -> {
            Map<String, Object> body = Json.parseObject(req.body()); // invalid JSON -> automatic 400 Bad Request
            String name = (String) body.get("name");
            int age = ((Number) body.get("age")).intValue();      // JSON numbers arrive as Long (or Double if they have a decimal point)
            List<?> tags = (List<?>) body.get("tags");             // JSON arrays arrive as List
            @SuppressWarnings("unchecked")
            Map<String, Object> address = (Map<String, Object>) body.get("address"); // nested objects arrive as Map
            res.json(Map.of("greeting", "Hi " + name, "nextYear", age + 1, "tagCount", tags.size(), "city", address.get("city")));
        });

        // POST [1, 2, 3.5]
        server.post("/json/sum", (req, res) -> {
            List<?> numbers = (List<?>) req.json();
            double sum = 0;
            for (Object n : numbers) sum += ((Number) n).doubleValue();
            res.json(Map.of("sum", sum));
        });

        // Validation: answer 400 with a JSON error. Missing fields come back as null, so check before casting.
        server.post("/json/validate", (req, res) -> {
            Map<String, Object> body = Json.parseObject(req.body());
            if (!(body.get("email") instanceof String email) || !email.contains("@")) {
                res.status(400).json(Map.of("error", "email is required"));
                return;
            }
            res.status(201).json(Map.of("ok", true, "email", email));
        });

        // ---------- Query string, form posts, everything at once ----------

        // GET /search?q=java&page=2
        server.get("/search", (req, res) -> {
            String q = req.query("q");                                              // null if missing
            int page = Integer.parseInt(Objects.requireNonNullElse(req.query("page"), "1")); // bad number -> automatic 400
            if (q == null) throw new WebServer.HttpError(400, "q is required");    // plain-text error with any status
            res.json(Map.of("q", q, "page", page, "allParams", req.queryMap()));
        });

        // HTML form (application/x-www-form-urlencoded): name=Ann&city=Bern
        server.post("/form", (req, res) -> {
            Map<String, String> form = Request.parseForm(req.body());
            res.html("<p>Thanks " + escapeHtml(form.get("name")) + "</p>"); // escape user input before putting it in HTML
        });

        // req.toMap() merges query params + form OR JSON body + path params into one Map (later ones win).
        server.post("/merge/:id", (req, res) -> res.json(req.toMap()));

        // ---------- Headers, cookies, redirects, custom responses ----------

        server.get("/whoami", (req, res) -> res.json(Map.of(
            "ip", req.ip(),
            "userAgent", Objects.toString(req.header("User-Agent"), "unknown"), // header names are case-insensitive
            "cookie", Objects.toString(req.header("Cookie"), ""))));

        server.get("/set-cookie", (req, res) -> res.cookie("session", "abc123").cookie("theme", "dark", "Path=/; Max-Age=31536000").send("cookies set"));
        server.get("/read-cookie", (req, res) -> res.send("session = " + req.cookie("session")));

        // File upload: <form method="post" action="/upload" enctype="multipart/form-data"><input type="file" name="photo"></form>
        server.post("/upload", (req, res) -> {
            UploadedFile f = req.file("photo");
            if (f == null) throw new WebServer.HttpError(400, "no file");
            Files.createDirectories(Path.of("uploads"));
            f.saveTo(Path.of("uploads", UUID.randomUUID() + ".bin")); // never use f.fileName() as a path directly
            res.json(Map.of("name", f.fileName(), "size", f.size(), "title", Objects.toString(req.form().get("title"), "")));
        });

        // Repeated query params: /tags?t=a&t=b
        server.get("/tags", (req, res) -> res.json(req.queryAll("t")));
        server.get("/old-page", (req, res) -> res.redirect("/"));
        server.get("/download", (req, res) -> res.header("Content-Disposition", "attachment; filename=\"hello.txt\"").send("hello file"));
        server.get("/about", (req, res) -> res.file("public/index.html")); // serve an HTML page from a route
        server.get("/null-safe", (req, res) -> {
            Map<String, Object> m = new LinkedHashMap<>(); // Map.of() refuses null values and has random order; LinkedHashMap allows both
            m.put("value", null);
            m.put("list", List.of(1, 2, 3));
            res.json(m);
        });

        // ---------- "Middleware": wrap handlers (auth, CORS, timing ...) ----------

        server.get("/admin", (req, res) -> res.send("welcome " + req.<Map<String, Object>>attr("user").get("name")));
        server.get("/api-admin", requireToken("secret", (req, res) -> res.send("welcome API admin"))); // per-route wrapper alternative
        server.any("/api/*", cors((req, res) -> res.json(Map.of("path", req.param("*"), "method", req.method()))));

        // ---------- CRUD with the database ----------

        server.get("/todos", (req, res) -> res.json(db.query("SELECT * FROM todos ORDER BY id")));
        server.get("/todos/:id", (req, res) -> {
            Map<String, Object> todo = db.queryOne("SELECT * FROM todos WHERE id = ?", Integer.parseInt(req.param("id")));
            if (todo == null) throw new WebServer.HttpError(404, "todo not found");
            res.json(todo);
        });
        server.post("/todos", (req, res) -> {
            Map<String, Object> body = Json.parseObject(req.body());
            if (!(body.get("title") instanceof String title) || title.isBlank()) throw new WebServer.HttpError(400, "title is required");
            Object id = db.insert("INSERT INTO todos (title) VALUES (?)", title); // returns the new auto-increment id
            Map<String, Object> created = db.queryOne("SELECT * FROM todos WHERE id = ?", id);
            res.status(201).json(created); // note: SQLite returns booleans as 0/1
        });
        server.delete("/todos/:id", (req, res) -> {
            int n = db.update("DELETE FROM todos WHERE id = ?", Integer.parseInt(req.param("id")));
            res.status(n == 0 ? 404 : 204);
        });

        // ---------- WebSockets ----------

        // Simple echo
        server.ws("/ws/echo", (ws, msg) -> ws.send("echo: " + msg));

        // Chat room with JSON messages, broadcast to everyone. Connect to /ws/chat?name=Ann
        Set<WebSocket> clients = new CopyOnWriteArraySet<>();
        server.ws("/ws/chat", new WebSocket.Handler() {
            @Override public void onOpen(WebSocket ws) { clients.add(ws); }
            @Override public void onMessage(WebSocket ws, String text) {
                Map<String, Object> in = Json.parseObject(text);                     // {"text":"hello"}
                String out = Json.stringify(Map.of("from", Objects.toString(ws.request().query("name"), "anon"), "text", in.get("text")));
                for (WebSocket c : clients) if (c.isOpen()) c.send(out);
            }
            @Override public void onClose(WebSocket ws, int code, String reason) { clients.remove(ws); }
        });

        // ---------- Logging to a file instead of the console ----------

        Path log = Path.of("access.log");
        server.logger(line -> {
            System.out.println(line);
            try { Files.writeString(log, line + System.lineSeparator(), StandardOpenOption.CREATE, StandardOpenOption.APPEND); }
            catch (Exception e) { e.printStackTrace(); }
        });

        server.start(8080);                // all interfaces (0.0.0.0): reachable from other devices on your network
        // server.start("127.0.0.1", 8080); // this machine only
    }

    static WebServer.Handler requireToken(String token, WebServer.Handler next) {
        return (req, res) -> {
            if (!("Bearer " + token).equals(req.header("Authorization"))) throw new WebServer.HttpError(401, "Unauthorized");
            next.handle(req, res);
        };
    }

    static WebServer.Handler cors(WebServer.Handler next) {
        return (req, res) -> {
            res.header("Access-Control-Allow-Origin", "*")
               .header("Access-Control-Allow-Headers", "Content-Type, Authorization")
               .header("Access-Control-Allow-Methods", "GET, POST, PUT, PATCH, DELETE, OPTIONS");
            if (req.method().equals("OPTIONS")) { res.status(204); return; } // browser preflight
            next.handle(req, res);
        };
    }

    static String escapeHtml(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }
}
