# webApplicationJava

Tiny, dependency-free Java 17+ web library: HTTP routes with path params, WebSockets, static folder serving, JSON helpers and Apache combined-format access logs.

## Get the jar
- Every push: **Actions → build → artifact `webapp-jar`**
- Every push to `main`: a **GitHub Release** `v1.0.<build>` is created automatically with the jar (manual `v*` tags/releases also get the jar)
- Local: `mvn package` → `target/webapp-1.0-SNAPSHOT.jar`

## Example
```java
import io.github.akicou.webapp.*;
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

## API
| | |
|---|---|
| `WebServer` | `get/post/put/patch/delete/any/route(method, path, handler)`, `ws(path, handler)`, `staticFiles(dir)`, `logger(..)`, `start(port)`, `stop()` |
| `Request` | `method() path() param() query() queryMap() header() headers() body() bodyBytes() json() toMap() ip()` |
| `Response` | `status() header() type() send(String/byte[]) html() json(obj) file(path) redirect()` |
| `WebSocket` | `send(String/byte[]) close() isOpen() request()`; `WebSocket.Handler`: `onOpen onMessage onBinary onClose onError` |
| `Json` | `stringify(Map/List/array/...)`, `parse(String)`, `parseObject(String)` |

Routes are matched in registration order before static files. Path segments: `:name` params, trailing `*` wildcard (`req.param("*")`).
