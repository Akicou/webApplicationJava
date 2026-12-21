# webApplicationJava

Tiny, dependency-free Java 17+ web library: HTTP routes with path params, WebSockets, static folder serving, JSON helpers and Apache combined-format access logs.

## Get the jar
- Every push: **Actions → build → artifact `webapp-jar`**
- Every push to `main`: a **GitHub Release** `v2.0.<build>` is created automatically with the jar (manual `v*` tags/releases also get the jar)
- Local: `mvn package` → `target/webapp-1.0-SNAPSHOT.jar`

Two jars per release:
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

**Automatic 400s**: any `IllegalArgumentException` from a handler, including bad JSON and `Integer.parseInt("x")`, becomes `400 Bad Request`. Anything else becomes `500`.

## API
| | |
|---|---|
| `WebServer` | `get/post/put/patch/delete/any/route(method, path, handler)`, `ws(path, handler)`, `staticFiles(dir)`, `logger(..)`, `start(port)` (all interfaces), `start(host, port)`, `stop()` |
| `Request` | `method() path() param() query() queryMap() header() headers() body() bodyBytes() json() toMap() ip()` |
| `Response` | `status() header() type() send(String/byte[]) html() json(obj) file(path) redirect()` |
| `WebSocket` | `send(String/byte[]) close() isOpen() request()`; `WebSocket.Handler`: `onOpen onMessage onBinary onClose onError` |
| `Db` | `Db.connect(url[, user, pass])`, `query(sql, args...)` → `List<Map>`, `queryOne`, `scalar`, `update` → row count, `insert` → new id, `transaction(tx -> ...)`, `close()` |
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
Always pass values as `?` parameters, never by string concatenation (SQL injection). Errors are thrown as `Db.DbException` (unchecked). Connections are pooled and thread-safe.
