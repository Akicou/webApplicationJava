# webApplicationJava

Tiny, dependency-free Java 17+ web library: HTTP routes with path params, WebSockets, static folder serving, JSON helpers and Apache combined-format access logs.

## Get the jar
- Every push: **Actions → build → artifact `webapp-jar`**
- Every push to `main`: a **GitHub Release** `v2.0.<build>` is created automatically with the jar (manual `v*` tags/releases also get the jar)
- Local: `mvn package` → `target/webapp-1.0-SNAPSHOT.jar`

Every release is built only after the test suite passes. Two jars per release:
- `webapp-x.jar` (~35 KB): the library only. For `Db`, add your JDBC driver jar to the classpath.
- `webapp-x-all.jar` (~15 MB): library + SQLite, PostgreSQL and MS SQL Server drivers. Use this one if unsure.

## Example
```java
import webapp.*;
import java.util.Map;

public class App {
    public static void main(String[] args) throws Exception {
        new WebServer()
            .staticFiles("public")                       // "/" -> public/index.html, "/css/a.css" -> public/css/a.css
            .get("/about", (req, res) -> res.file("pages/about.html"))
            .get("/users/:id", (req, res) -> res.json(Map.of("id", req.param("id"), "query", req.queryMap())))
            .post("/echo", (req, res) -> res.json(req.toMap())) // query + form/JSON body + path params as a Map
            .get("/secret", (req, res) -> { throw new WebServer.HttpError(403, "Forbidden"); })
            .ws("/chat", (ws, msg) -> ws.send("echo: " + msg))
            .start(8080);
    }
}
```
Log line: `127.0.0.1 - - [21/Dec/2026:06:41:35 +0000] "GET / HTTP/1.1" 200 14 "-" "curl/8.5.0"` (change sink with `.logger(line -> ...)`, `null` to disable).

## Cookbook
More in [`examples/App.java`](examples/App.java): a runnable app with every snippet below plus CRUD, cookies, CORS, auth, WebSocket chat and file logging.

**JSON body → Map**
```java
// POST {"name":"Ann","age":31,"tags":["a","b"],"address":{"city":"Bern"}}
server.post("/people", (req, res) -> {
    Map<String, Object> body = Json.parseObject(req.body());   // invalid JSON -> automatic 400
    String name = (String) body.get("name");
    int age = ((Number) body.get("age")).intValue();           // numbers arrive as Long, or Double with a decimal point
    List<?> tags = (List<?>) body.get("tags");                 // arrays arrive as List
    Map<?, ?> address = (Map<?, ?>) body.get("address");       // objects arrive as Map
    res.status(201).json(Map.of("name", name, "age", age, "city", address.get("city")));
});
```
**JSON array body**: `List<?> items = (List<?>) req.json();`

**Validation**: missing fields are `null`, so check before casting:
```java
if (!(body.get("email") instanceof String email)) { res.status(400).json(Map.of("error", "email is required")); return; }
// or plain text with any status:
throw new WebServer.HttpError(400, "email is required");
```
**Query, form, everything at once**
```java
String q = req.query("q");                                  // ?q=java, null if missing
Map<String, String> form = Request.parseForm(req.body());   // name=Ann&city=Bern
Map<String, Object> all = req.toMap();                      // query + form/JSON body + path params
```
**Building JSON responses**: `Map.of` refuses `null` and has random key order; use `LinkedHashMap` when that matters. Lists, arrays and nested maps work.

**Automatic 400s**: malformed JSON becomes `400 Bad Request`. Any other `IllegalArgumentException` from a handler (e.g. `Integer.parseInt("x")`) also becomes 400, **and its stack trace is printed**, since it may be a bug in your code. Anything else becomes `500`.

**Cookies**
```java
res.cookie("session", token);                              // Path=/; HttpOnly; SameSite=Lax (JavaScript can't read it)
res.cookie("theme", "dark", "Path=/; Max-Age=31536000");   // your own attributes; call cookie() as often as you like
res.clearCookie("session");
String token = req.cookie("session");                      // null if absent
```
**File uploads** (`<form method="post" enctype="multipart/form-data">`)
```java
UploadedFile f = req.file("photo");          // null if no file chosen
f.fileName(); f.contentType(); f.size(); f.bytes();
f.saveTo(Path.of("uploads", UUID.randomUUID() + ".jpg"));  // don't build paths from f.fileName(): it comes from the user
String title = req.form().get("title");      // the other form fields
```
**Repeated query params**: `?tag=a&tag=b` → `req.queryAll("tag")` gives `["a","b"]` (`req.query("tag")` gives the last).

**WebSocket: client IP, JSON messages, broadcast**
```java
Set<WebSocket> clients = ConcurrentHashMap.newKeySet();   // java.util.concurrent.ConcurrentHashMap

server.ws("/ws/game", new WebSocket.Handler() {
    @Override public void onOpen(WebSocket ws) {
        clients.add(ws);
        String ip = ws.request().ip();                     // IP of the client (behind a proxy: check X-Forwarded-For)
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
                String out = Json.stringify(Map.of("type", "chat", "text", Objects.toString(msg.get("text"), "")));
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

**WebSocket: sending to specific clients (by name, rooms, from an HTTP route)**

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
            case "join" -> rooms.computeIfAbsent(room, k -> ConcurrentHashMap.newKeySet()).add(ws); // {"type":"join","room":"r1"}
            case "room" -> {                                      // {"type":"room","room":"r1","text":"hi"}: everyone in the room but the sender
                for (WebSocket c : rooms.getOrDefault(room, Set.of())) if (c != ws) trySend(c, out);
            }
            case "all" -> online.values().forEach(c -> trySend(c, out)); // everyone
            default -> trySend(ws, "{\"error\":\"unknown type\"}");
        }
    }

    @Override public void onClose(WebSocket ws, int code, String reason) {
        String name = ws.request().query("name");
        if (name != null) online.remove(name, ws);                // only if it is this connection (not a newer one with the same name)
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
/** Sends without throwing: a client can disconnect at any moment, and one dead client must not stop a loop over the others. */
static boolean trySend(WebSocket ws, String text) {
    if (!ws.isOpen()) return false;
    try { ws.send(text); return true; } catch (java.io.UncheckedIOException e) { return false; }
}
```

## Configuration
```java
new WebServer()
    .allowOrigins("https://my-frontend.example")  // pages allowed to open WebSockets; default: same host+port only; "*" = any
    .maxConnections(10_000)       // more simultaneous connections get 503
    .maxBodySize(50_000_000)      // bytes; default 10 MB, larger requests get 413
    .requestTimeout(30_000)       // ms a client gets to send its headers; slow clients are cut off
    .wsPingInterval(30_000)       // ms; WebSockets that don't answer a ping are closed
    .start("127.0.0.1", 8080);    // or start(8080) for all interfaces
Db db = Db.connect(url, user, pass, 20);  // at most 20 open database connections (default 10)
```
Static files and `res.file(...)` are streamed (any size), support browser caching (ETag, 304) and Range requests (video seeking). Requests with both `Content-Length` and `Transfer-Encoding` are rejected, and header values containing line breaks throw (no header injection).

## API
| | |
|---|---|
| `WebServer` | `get/post/put/patch/delete/any/route(method, path, handler)`, `ws(path, handler)`, `staticFiles(dir)`, `allowOrigins(..)`, `maxConnections(n)`, `maxBodySize(n)`, `requestTimeout(ms)`, `wsPingInterval(ms)`, `logger(..)`, `start(port)` (all interfaces), `start(host, port)`, `stop()` |
| `Request` | `method() path() param() query() queryAll() queryMap() header() headers() cookie() cookies() form() file() files() body() bodyBytes() json() toMap() ip()` |
| `Response` | `status() header() type() send(String/byte[]) html() json(obj) file(path) redirect()` |
| `WebSocket` | `send(String/byte[]) close() isOpen() request()`; `WebSocket.Handler`: `onOpen onMessage onBinary onClose onError` |
| `Db` | `Db.connect(url[, user, pass[, maxConnections]])`, `query(sql, args...)` → `List<Map>`, `queryOne`, `scalar`, `update` → row count, `insert` → new id, `transaction(tx -> ...)`, `close()` |
| `Json` | `stringify(Map/List/array/...)`, `parse(String)`, `parseObject(String)` |

Routes are matched in registration order before static files. Path segments: `:name` params, trailing `*` wildcard (`req.param("*")`).

## Database
```java
Db db = Db.connect("jdbc:sqlite:app.db");
// Db.connect("jdbc:postgresql://localhost:5432/mydb", "user", "pass");
// Db.connect("jdbc:sqlserver://localhost:1433;databaseName=mydb;encrypt=false", "sa", "pass");

db.update("CREATE TABLE IF NOT EXISTS users (id INTEGER PRIMARY KEY, name VARCHAR(100))");
server.get("/users/:id", (req, res) -> res.json(db.queryOne("SELECT * FROM users WHERE id = ?", Integer.parseInt(req.param("id")))));
server.post("/users", (req, res) -> {
    Map<String, Object> body = req.toMap();
    Object id = db.insert("INSERT INTO users (name) VALUES (?)", body.get("name")); // new auto-increment id
    res.status(201).json(Map.of("id", id));
});
db.transaction(tx -> { tx.update("..."); tx.update("..."); return null; }); // rolls back if anything throws
```
**Iterating over multiple rows**

`db.query(...)` returns a `List<Map<String, Object>>`: one Map per row, column name to value, in the order of your `ORDER BY`.
```java
List<Map<String, Object>> rows = db.query(
    "SELECT id, username, score, last_login FROM users WHERE score >= ? ORDER BY score DESC", 10);

if (rows.isEmpty()) System.out.println("no users found");
System.out.println(rows.size() + " users");

for (Map<String, Object> row : rows) {
    int id = ((Number) row.get("id")).intValue();        // numbers: cast to Number, then convert (Integer/Long vary by driver)
    String name = (String) row.get("username");
    double score = ((Number) row.get("score")).doubleValue();
    Object lastLogin = row.get("last_login");            // NULL in the database -> null here: check before casting
    System.out.println(id + ": " + name + " " + score + (lastLogin == null ? " (never logged in)" : " last seen " + lastLogin));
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

// Turn rows into your own type
record User(int id, String name) {}
List<User> users = new ArrayList<>();
for (Map<String, Object> row : rows) users.add(new User(((Number) row.get("id")).intValue(), (String) row.get("username")));
```
In routes, rows can go straight to JSON, and `LIMIT`/`OFFSET` keeps big tables from being loaded all at once:
```java
server.get("/leaderboard", (req, res) -> res.json(db.query("SELECT username, score FROM users ORDER BY score DESC LIMIT 10")));

server.get("/users", (req, res) -> {                     // /users?page=2
    int page = Math.max(1, Integer.parseInt(Objects.requireNonNullElse(req.query("page"), "1")));
    res.json(db.query("SELECT id, username FROM users ORDER BY id LIMIT ? OFFSET ?", 20, (page - 1) * 20));
});
```

Always pass values as `?` parameters, never by string concatenation (SQL injection). Errors are thrown as `Db.DbException` (unchecked). Connections are pooled (max 10 by default) and thread-safe.
