# webApplicationJava

A web server library for Java 17+ with no dependencies: routes, middleware, WebSockets, templates, static files and a small database helper.

Documentation: https://akicou.github.io/webApplicationJava/

## Getting started
1. Install a JDK, version 17 or newer (21+ runs each connection on a virtual thread).
2. Download a jar from the [latest release](https://github.com/Akicou/webApplicationJava/releases/latest):
   - `webapp-<version>-all.jar` (about 15 MB) includes the SQLite, PostgreSQL and SQL Server drivers. Take this one if you're unsure.
   - `webapp-<version>.jar` (about 90 KB) is the library alone. Add a JDBC driver yourself if you use `Db`.
3. Put it next to your code:
   ```
   myapp/
     webapp-<version>-all.jar
     App.java
     public/index.html      static files, served at /
     views/                 templates for res.render(...)
   ```
4. Compile and run from that folder (`public/` and `views/` are relative to where you run it):
   ```sh
   # macOS / Linux
   javac -cp webapp-<version>-all.jar App.java && java -cp webapp-<version>-all.jar:. App
   # Windows: ; instead of :
   javac -cp webapp-<version>-all.jar App.java && java -cp "webapp-<version>-all.jar;." App
   ```
5. Open http://localhost:8080.

The library isn't on Maven Central. To use it from Maven or Gradle, install the downloaded jar into your local repository:
```sh
mvn install:install-file -Dfile=webapp-<version>.jar \
    -DgroupId=io.github.akicou -DartifactId=webapp -Dversion=<version> -Dpackaging=jar
```
then depend on `io.github.akicou:webapp:<version>` (Gradle: add `mavenLocal()` to `repositories`).

## Example
```java
import webapp.*;
import java.util.Map;

public class App {
    public static void main(String[] args) throws Exception {
        new WebServer()
            // "/" -> public/index.html, "/css/a.css" -> public/css/a.css
            .staticFiles("public")
            .get("/about", (req, res) -> res.file("pages/about.html"))
            .get("/users/:id", (req, res) -> res.json(Map.of("id", req.param("id"), "query", req.queryMap())))
            // query + form/JSON body + path params as a Map
            .post("/echo", (req, res) -> res.json(req.toMap()))
            .get("/secret", (req, res) -> { throw new WebServer.HttpError(403, "Forbidden"); })
            .ws("/chat", (ws, msg) -> ws.send("echo: " + msg))
            .start(8080);
    }
}
```
Routes are matched in the order you add them, before static files. `:name` is a path parameter, and a trailing `*` matches the rest of the path (`req.param("*")`).

## Cookbook
[`examples/App.java`](examples/App.java) is a runnable app using most of these, plus CRUD, CORS, templates, a WebSocket chat and file logging.

### JSON body
```java
// POST {"name":"Ann","age":31,"tags":["a","b"],"address":{"city":"Bern"}}
server.post("/people", (req, res) -> {
    Map<String, Object> body = Json.parseObject(req.body());   // invalid JSON -> automatic 400
    String name = (String) body.get("name");
    // numbers arrive as Long, or Double with a decimal point
    int age = ((Number) body.get("age")).intValue();
    List<?> tags = (List<?>) body.get("tags");                 // arrays arrive as List
    Map<?, ?> address = (Map<?, ?>) body.get("address");       // objects arrive as Map
    res.status(201).json(Map.of("name", name, "age", age, "city", address.get("city")));
});
```
A JSON array body: `List<?> items = (List<?>) req.json();`. For responses, `Map.of` refuses `null` and has no fixed key order; use a `LinkedHashMap` when either matters. Records become JSON objects.

### Validation
Missing fields are `null`, so check before casting:
```java
if (!(body.get("email") instanceof String email)) {
    res.status(400).json(Map.of("error", "email is required"));
    return;
}
// or plain text with any status:
throw new WebServer.HttpError(400, "email is required");
```

### Query strings and forms
```java
String q = req.query("q");                                  // ?q=java, null if missing
// ?tag=a&tag=b -> ["a","b"]; query("tag") gives the last
List<String> tags = req.queryAll("tag");
Map<String, String> form = req.form();                      // name=Ann&city=Bern
Map<String, Object> all = req.toMap();                      // query + form/JSON body + path params
```

### Cookies
```java
// Path=/; HttpOnly; SameSite=Lax (JavaScript can't read it)
res.cookie("session", token);
res.cookie("theme", "dark", "Path=/; Max-Age=31536000");   // your own attributes
res.clearCookie("session");
String token = req.cookie("session");                      // null if absent
```

### File uploads
For `<form method="post" enctype="multipart/form-data">`:
```java
UploadedFile f = req.file("photo");          // null if no file chosen
f.fileName(); f.contentType(); f.size(); f.bytes();
// don't build paths from f.fileName(): it comes from the user
f.saveTo(Path.of("uploads", UUID.randomUUID() + ".jpg"));
String title = req.form().get("title");      // the other form fields
```

### WebSocket: client IP, JSON messages, broadcast
```java
Set<WebSocket> clients = ConcurrentHashMap.newKeySet();   // java.util.concurrent.ConcurrentHashMap

server.ws("/ws/game", new WebSocket.Handler() {
    @Override public void onOpen(WebSocket ws) {
        clients.add(ws);
        // IP of the client (behind a proxy: check X-Forwarded-For)
        String ip = ws.request().ip();
        String name = ws.request().query("name");          // from ws://host/ws/game?name=Ann
        System.out.println(name + " connected from " + ip);
    }

    @Override public void onMessage(WebSocket ws, String text) {
        Map<String, Object> msg;
        try {
            msg = Json.parseObject(text);                  // {"type":"guess","word":"apple"}
        } catch (Json.JsonException e) {
            ws.send(Json.stringify(Map.of("type", "error", "message", "invalid JSON")));
            return;
        }
        switch (String.valueOf(msg.get("type"))) {
            case "guess" -> {
                String word = Objects.toString(msg.get("word"), "");
                ws.send(Json.stringify(Map.of("type", "result", "word", word, "ip", ws.request().ip())));
            }
            case "chat" -> {                               // send to everyone connected
                String text = Objects.toString(msg.get("text"), "");
                String out = Json.stringify(Map.of("type", "chat", "text", text));
                for (WebSocket c : clients) trySend(c, out);  // trySend: see the next example
            }
            default -> ws.send(Json.stringify(Map.of("type", "error", "message", "unknown type")));
        }
    }

    @Override public void onClose(WebSocket ws, int code, String reason) { clients.remove(ws); }
});
```
Browser side:
```js
const ws = new WebSocket(`ws://${location.host}/ws/game?name=Ann`);
ws.onopen = () => ws.send(JSON.stringify({ type: "guess", word: "apple" }));
ws.onmessage = (e) => console.log(JSON.parse(e.data));   // {type: "result", word: "apple", ip: "..."}
```
If the page is not served by this server (e.g. VS Code Live Server on port 5500), allow it: `server.allowOrigins("http://127.0.0.1:5500")`.

### WebSocket: sending to specific clients

Keep your own maps from names/rooms to connections:
```java
Map<String, WebSocket> online = new ConcurrentHashMap<>();        // name -> connection
Map<String, Set<WebSocket>> rooms = new ConcurrentHashMap<>();    // room -> connections

server.ws("/ws/play", new WebSocket.Handler() {
    @Override public void onOpen(WebSocket ws) {
        String name = ws.request().query("name");                 // ws://host/ws/play?name=Ann
        if (name == null || online.putIfAbsent(name, ws) != null) ws.close(4000, "name missing or taken");
    }

    @Override public void onMessage(WebSocket ws, String text) {
        Map<String, Object> msg = Json.parseObject(text);
        String from = ws.request().query("name");
        String room = Objects.toString(msg.get("room"), "");
        String out = Json.stringify(Map.of("from", from, "text", Objects.toString(msg.get("text"), "")));
        switch (String.valueOf(msg.get("type"))) {
            case "dm" -> {                                        // {"type":"dm","to":"Bob","text":"hi"}
                WebSocket to = online.get(String.valueOf(msg.get("to")));
                if (to == null || !trySend(to, out)) trySend(ws, "{\"error\":\"user not online\"}");
            }
            // {"type":"join","room":"r1"}
            case "join" -> rooms.computeIfAbsent(room, k -> ConcurrentHashMap.newKeySet()).add(ws);
            // {"type":"room","room":"r1","text":"hi"}: everyone in the room but the sender
            case "room" -> {
                for (WebSocket c : rooms.getOrDefault(room, Set.of())) if (c != ws) trySend(c, out);
            }
            case "all" -> online.values().forEach(c -> trySend(c, out)); // everyone
            default -> trySend(ws, "{\"error\":\"unknown type\"}");
        }
    }

    @Override public void onClose(WebSocket ws, int code, String reason) {
        String name = ws.request().query("name");
        // only if it is this connection (not a newer one with the same name)
        if (name != null) online.remove(name, ws);
        rooms.values().forEach(s -> s.remove(ws));
    }
});

// Push to a client from a normal HTTP route: POST /notify/Ann with any body
server.post("/notify/:name", (req, res) -> {
    WebSocket ws = online.get(req.param("name"));
    if (ws == null || !trySend(ws, req.body())) throw new WebServer.HttpError(404, "not online");
    res.send("sent");
});
```
```java
/** Sends without throwing: a client can disconnect at any moment,
 *  and one dead client must not stop a loop over the others. */
static boolean trySend(WebSocket ws, String text) {
    if (!ws.isOpen()) return false;
    try { ws.send(text); return true; } catch (java.io.UncheckedIOException e) { return false; }
}
```

## Middleware
Runs before your routes, static files and WebSocket handshakes, in the order added. Call `next.run()` to continue; code after it runs once the handler is done. Not calling it stops the request.
```java
// Timing / logging: before and after
server.use((req, res, next) -> {
    long start = System.nanoTime();
    next.run();
    System.out.println(req.path() + " took " + (System.nanoTime() - start) / 1_000_000 + " ms");
});

// Load the logged-in user once, for every handler and template
server.use((req, res, next) -> {
    String session = req.cookie("session");
    // no query for visitors without a session cookie
    if (session != null)
        req.attr("user", db.queryOne("SELECT * FROM users WHERE session = ?", session));
    // handlers: req.attr("user"), templates: {{ user.username }}
    next.run();
});

// Guard a path prefix: /admin and /admin/... (not /administrator)
server.use("/admin", (req, res, next) -> {
    // no next.run(): stops here
    if (req.attr("user") == null) { res.status(401).send("log in first"); return; }
    next.run();
});

// CORS for an API
server.use("/api", (req, res, next) -> {
    res.header("Access-Control-Allow-Origin", "*");           // kept even when the handler fails with 404/500
    if (req.method().equals("OPTIONS")) { res.status(204); return; }
    next.run();
});

// Turn exceptions into JSON errors
server.use("/api", (req, res, next) -> {
    try { next.run(); }
    catch (Db.DbException e) { res.status(503).json(Map.of("error", "database unavailable")); }
});
```
In a handler: `Map<String, Object> user = req.attr("user");`. Middleware also runs for WebSocket handshakes, so the `/admin` guard protects `server.ws("/admin/live", ...)` too. Middleware without a prefix runs for every request, images and CSS included, so keep it cheap or give it a prefix.

## Templates
`res.render("file", model)` fills in a template from the template folder (`server.templates("views")`; default: the working directory). The syntax is like Jinja:

```html
{# views/layout.html #}
<!DOCTYPE html>
<html>
<head><title>{% block title %}Wordle{% endblock %}</title></head>
<body>
  {% include "nav.html" %}
  {% block content %}{% endblock %}
</body>
</html>
```
```html
{# views/games.html #}
{% extends "layout.html" %}

{% block title %}Games of {{ user.username }}{% endblock %}

{% block content %}
<h1>{{ games | length }} games</h1>
<ul>
  {% for g in games %}
  <li class="{% if loop.first %}latest{% endif %}">
    {{ loop.index }}. {{ g.word | upper }} ({{ g.tries }} tries)
  </li>
  {% else %}
  <li>No games yet</li>
  {% endfor %}
</ul>
{% if user.score >= 100 and not user.banned %}
<p>Pro player!</p>
{% endif %}
{% endblock %}
```
```java
server.templates("views");
server.get("/games", (req, res) -> res.render("games.html", Map.of(
    // "user" comes from the middleware above
    "games", db.query("SELECT * FROM games WHERE userId = ? ORDER BY id DESC", 1))));
```

| Syntax | Meaning |
|---|---|
| `{{ user.name }}` `{{ list[0] }}` `{{ map["key"] }}` | Output, **HTML-escaped**. Works with Maps, Lists, arrays, records, getters (`getName()`), public fields |
| `{{ html \| raw }}` | Output without escaping (only for HTML you trust) |
| `{% if a and not b %}` `{% elif x > 2 %}` `{% else %}` `{% endif %}` | Operators: `== != < > <= >= and or not in`, `+ - * / %` |
| `{% for x in list %}` … `{% else %}` … `{% endfor %}` | `loop.index` (from 1), `loop.index0`, `loop.first`, `loop.last`, `loop.length`; `{% for key, value in map %}`; `range(5)` |
| `{% set total = price * qty %}` | Variable |
| `{% include "nav.html" %}` | Insert another template (sees the same variables) |
| `{% extends "layout.html" %}` + `{% block name %}…{% endblock %}` | Layouts (can be nested) |
| `{# comment #}` | Not in the output |
| `{% raw %}{{ not a tag }}{% endraw %}` | Literal text (e.g. for Vue templates) |

**Filters**: `upper lower capitalize trim length default("x") join(", ") first last reverse sort sort("field") round(2) replace("a","b") truncate(20) json raw escape urlencode`. Your own: `server.templates().filter("money", (v, args) -> String.format("%.2f CHF", ((Number) v).doubleValue()))`, then `{{ price | money }}`. Variables for every template: `server.templates().global("siteName", "Wordle")`.

Differences from Jinja:
- A line holding only a `{% tag %}` disappears completely, so loops and ifs don't leave blank lines.
- A typo like `{{ user.nmae }}` on a Java object fails with `games.html:12: no property 'nmae' on User` instead of printing nothing. Missing Map keys and variables print empty; `| default("...")` handles them.
- Comparing a missing value (`{% if user.score > 10 %}` with no user) is false instead of an error.
- Edited templates are picked up without a restart, and templates can't load files outside the template folder.
- No macros, no `super()`, and no method calls with arguments. Prepare such data in the handler.

### Templates in JavaScript files
In `.js`, `.mjs` and `.json` templates, `{{ x }}` prints a **JavaScript value** (JSON), not escaped HTML: strings get quotes and escapes, Lists become arrays, Maps and records become objects. The rendered file is always valid JavaScript, and quotes or `</script>` in the data can't break it.

To keep the **template itself** valid JavaScript (no red squiggles in your editor), use the comment form. The placeholder value after the comment is replaced:
```js
// views/game.js
const player = /*{{ player }}*/ null;          // -> const player = {"username":"Ann","score":42};
const words = /*{{ words }}*/ [];              // -> const words = ["apple","house"];
const maxTries = /*{{ maxTries }}*/ 6;         // -> const maxTries = 6;
const wsUrl = /*{{ wsUrl }}*/ "/ws/game";
/*{% if player.score >= 100 %}*/
showProBadge();
/*{% endif %}*/
```
```java
server.get("/js/game.js", (req, res) -> {
    // full DB row from the middleware
    Map<String, Object> user = req.attr("user");
    // only the fields the browser needs
    Map<String, Object> player = user == null ? null
        : Map.of("username", user.get("username"), "score", user.get("score"));
    res.render("game.js", Map.of("player", player == null ? Map.of() : player,
        // served as text/javascript
        "words", List.of("apple", "house"), "maxTries", 6, "wsUrl", "/ws/game"));
});
```
```html
<script src="/js/game.js"></script>
```
Everything in a JavaScript template is readable in the browser. Pick fields explicitly as above; a whole `SELECT *` row can contain password hashes or session tokens.

The same comment form works inside `<script>` blocks of HTML templates (`const user = /*{{ user }}*/ null;`); there `{{ user | json }}` does the same. Don't write `"{{ name }}"` inside JavaScript in an HTML template: that applies HTML escaping, which is wrong for JavaScript.

### JavaScript files in the public folder
JS files served by `staticFiles(...)` can contain template variables too, without writing a route for each:
```java
server.staticFiles("public").renderStaticJs(true);

// Variables come from middleware (there is no route handler for a static file) ...
server.use((req, res, next) -> {
    Map<String, Object> user = req.attr("user");          // e.g. set by your login middleware
    req.attr("player", user == null ? Map.of() : Map.of("username", user.get("username")));
    next.run();
});
server.use("/js/game.js", (req, res, next) -> {           // ... also for just one file
    req.attr("words", db.query("SELECT word FROM words"));
    next.run();
});
// ... or are the same for every file:
server.templates().global("maxTries", 6);
```
```js
// public/js/game.js
const player = /*{{ player }}*/ null;
const words = /*{{ words }}*/ [];
const maxTries = /*{{ maxTries }}*/ 6;
const page = /*{{ request.path }}*/ "";
/*{% if player.username %}*/
console.log("Welcome back", player.username);
/*{% endif %}*/
```
Only the comment form (`/*{{ }}*/`, `/*{% %}*/`) is replaced in public files. Plain `{{ }}` is left alone, so libraries in the folder keep working: Vue, which contains `{{` in its code, is served byte-for-byte unchanged. Files without comment tags are served as before, with browser caching; rendered ones get `Cache-Control: no-cache` and no ETag, since their content can differ per user. This applies to `.js` and `.mjs` files only, and only after `renderStaticJs(true)`. A template error gives a 500 and logs `js/game.js:12: ...`.

## Database
```java
Db db = Db.connect("jdbc:sqlite:app.db");
// Db.connect("jdbc:postgresql://localhost:5432/mydb", "user", "pass");
// Db.connect("jdbc:sqlserver://localhost:1433;databaseName=mydb;encrypt=false", "sa", "pass");

db.update("CREATE TABLE IF NOT EXISTS users (id INTEGER PRIMARY KEY, name VARCHAR(100))");
server.get("/users/:id", (req, res) ->
    res.json(db.queryOne("SELECT * FROM users WHERE id = ?", Integer.parseInt(req.param("id")))));
server.post("/users", (req, res) -> {
    Map<String, Object> body = req.toMap();
    Object id = db.insert("INSERT INTO users (name) VALUES (?)", body.get("name")); // new auto-increment id
    res.status(201).json(Map.of("id", id));
});
db.transaction(tx -> { tx.update("..."); tx.update("..."); return null; }); // rolls back if anything throws
```
### Iterating over rows

`db.query(...)` returns a `List<Map<String, Object>>`: one Map per row, column name to value, in the order of your `ORDER BY`.
```java
List<Map<String, Object>> rows = db.query(
    "SELECT id, username, score, last_login FROM users WHERE score >= ? ORDER BY score DESC", 10);

if (rows.isEmpty()) System.out.println("no users found");
System.out.println(rows.size() + " users");

for (Map<String, Object> row : rows) {
    // numbers: cast to Number, then convert (Integer/Long vary by driver)
    int id = ((Number) row.get("id")).intValue();
    String name = (String) row.get("username");
    double score = ((Number) row.get("score")).doubleValue();
    // NULL in the database -> null here: check before casting
    Object lastLogin = row.get("last_login");
    String seen = lastLogin == null ? "never logged in" : "last seen " + lastLogin;
    System.out.println(id + ": " + name + " " + score + " (" + seen + ")");
}

// Build your own result while iterating, e.g. a ranked leaderboard
List<Map<String, Object>> leaderboard = new ArrayList<>();
int rank = 1;
for (Map<String, Object> row : rows) {
    Map<String, Object> entry = new LinkedHashMap<>();
    entry.put("rank", rank++);
    entry.put("name", row.get("username"));
    entry.put("score", row.get("score"));
    leaderboard.add(entry);
}

// Collect one column
List<String> names = new ArrayList<>();
for (Map<String, Object> row : rows) names.add((String) row.get("username"));
// same with streams: rows.stream().map(r -> (String) r.get("username")).toList();

```
In routes, rows can go straight to JSON, and `LIMIT`/`OFFSET` keeps big tables from being loaded all at once:
```java
server.get("/leaderboard", (req, res) ->
    res.json(db.query("SELECT username, score FROM users ORDER BY score DESC LIMIT 10")));

server.get("/users", (req, res) -> {                     // /users?page=2
    int page = Math.max(1, Integer.parseInt(Objects.requireNonNullElse(req.query("page"), "1")));
    res.json(db.query("SELECT id, username FROM users ORDER BY id LIMIT ? OFFSET ?", 20, (page - 1) * 20));
});
```

Always pass values as `?` parameters, never by string concatenation (SQL injection). Errors are thrown as `Db.DbException` (unchecked). Connections are pooled and thread-safe: at most 10 by default, `Db.connect(url, user, pass, 20)` for more. Any JDBC driver works; the `-all` jar includes SQLite, PostgreSQL and SQL Server.

## Configuration
```java
new WebServer()
    // pages allowed to open WebSockets; default: same host+port only; "*" = any
    .allowOrigins("https://my-frontend.example")
    .maxConnections(10_000)       // more simultaneous connections get 503
    .maxBodySize(50_000_000)      // bytes; default 10 MiB, larger requests get 413
    .requestTimeout(30_000)       // ms a client gets to send its headers; slow clients are cut off
    .wsPingInterval(30_000)       // ms; WebSockets that don't answer a ping are closed
    .logger(line -> ...)          // access log sink; default: stdout, null turns it off
    .start("127.0.0.1", 8080);    // or start(8080) for all interfaces
```
The access log uses the Apache combined format: `127.0.0.1 - - [21/Dec/2026:06:41:35 +0000] "GET / HTTP/1.1" 200 14 "-" "curl/8.5.0"`.

Static files and `res.file(...)` are streamed, so size doesn't matter, and support browser caching (ETag, 304) and Range requests (video seeking). A folder requested without a trailing slash redirects to it.

## Errors and status codes
| What happens | Response |
|---|---|
| `throw new WebServer.HttpError(404, "not found")` | That status, the message as plain text |
| Invalid JSON (`Json.JsonException`) | 400 with the parse error |
| Any other `IllegalArgumentException`, e.g. `Integer.parseInt("x")` | 400, and the stack trace is printed (it may be a bug) |
| Any other exception | 500, stack trace printed |
| No route or file matches, or the method doesn't match | 404 (there is no 405) |
| Body over `maxBodySize` | 413 |
| Header line over 8 KB, or more than 100 headers | 431 |
| More than `maxConnections` open | 503 with `Retry-After` |
| WebSocket from an origin not in `allowOrigins` | 403 |
| Transfer-Encoding other than `chunked` | 501; with Content-Length too: 400 |

Error bodies are plain text. Headers set before the error, such as CORS headers from middleware, are kept. To return JSON errors, catch exceptions in a middleware (see above). `HEAD` requests are answered by `GET` routes. Exceptions in WebSocket handlers go to `onError`, which prints them by default.

## Deployment and limits
- **No HTTPS.** Put a reverse proxy (Caddy, nginx) in front for TLS and bind the app to `127.0.0.1`.
- Behind a proxy, `req.ip()` is the proxy's address. The real client is in `req.header("X-Forwarded-For")`; trust it only when the request came through your proxy. The proxy must pass the `Host` header on, or WebSocket origin checks fail.
- No HTTP/2, no response compression and no built-in sessions or CSRF tokens.
- `server.stop()` closes the listening socket and open connections.

Security defaults: template output is HTML-escaped, static files and templates can't be read from outside their folder, header values with line breaks are refused, ambiguous request bodies are rejected, and cookies set with `res.cookie(name, value)` are `HttpOnly; SameSite=Lax`.

## API
| Class | Methods |
|---|---|
| `WebServer` | `get/post/put/patch/delete/any(path, handler)`, `route(method, path, handler)`, `use([prefix, ]middleware)`, `ws(path, handler)`, `staticFiles(dir)`, `templates(dir)`, `templates()`, `renderStaticJs(on)`, `allowOrigins(..)`, `maxConnections(n)`, `maxBodySize(n)`, `requestTimeout(ms)`, `wsPingInterval(ms)`, `logger(..)`, `start([host, ]port)`, `port()`, `stop()`; `WebServer.HttpError(status, message)` |
| `Request` | `method() path() target() version() ip() param(name) params() query(name) queryAll(name) queryMap() queryString() header(name) headers() cookie(name) cookies() form() file(field) files() body() bodyBytes() json() toMap() attr(name[, value]) attrs()`; static `parseForm(s)`, `parseFormAll(s)` |
| `Response` | `status(n) header(n, v) addHeader(n, v) headerValues(n) removeHeader(n) type(t) cookie(n, v[, attrs]) clearCookie(n) send(String/byte[]) html(s) json(obj) render(file[, model]) file(path) redirect(url)`; static `mimeType(name)` |
| `WebSocket` | `send(String/byte[]) close([code, reason]) isOpen() request()`; `WebSocket.Handler`: `onOpen onMessage onBinary onClose onError` |
| `UploadedFile` | `field() fileName() contentType() size() bytes() saveTo(path)` |
| `Db` | `Db.connect(url[, user, pass[, maxConnections]])`, `query(sql, args...)` → `List<Map>`, `queryOne`, `scalar`, `update` → row count, `insert` → new id, `transaction(tx -> ...)`, `close()`; `Db.DbException` |
| `Templates` | `new Templates(dir)`, `render(file, model)`, `renderString(src, model)`, `filter(name, fn)`, `function(name, fn)`, `global(name, value)`, static `escape(text)`; `TemplateException` |
| `Json` | `stringify(obj)`, `parse(text)`, `parseObject(text)`; `Json.JsonException` |

## Builds and releases
Every push to `main` builds the jars, runs the tests and, if they pass, publishes a release `v2.0.<build number>` with release notes. The version number counts builds; it doesn't signal compatibility. To build yourself: `mvn package -Drevision=<version>` produces `target/webapp-<version>.jar` and `target/webapp-<version>-all.jar`.
