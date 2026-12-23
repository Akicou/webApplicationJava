# A small Java library for web apps

Routes, middleware, WebSockets, templates, static files, JSON and a database helper in one jar of under 100 KB, with no dependencies. Write a web app in plain Java, then run it with `java`.

<div class="buttons"><a class="button primary" href="https://github.com/Akicou/webApplicationJava/releases/latest">Download the jar</a><a class="button" href="#example">See an example</a><a class="button" href="https://github.com/Akicou/webApplicationJava">GitHub</a></div>

<ul class="features">
<li><strong>Routes</strong>Path parameters, query strings, forms, JSON bodies, cookies and file uploads.</li>
<li><strong>Middleware</strong>Logins, CORS, timing and error handling before and after any route.</li>
<li><strong>WebSockets</strong>Plain RFC 6455, with keep-alive pings and the client's IP.</li>
<li><strong>Templates</strong>Jinja-like, always HTML-escaped, and valid inside JavaScript files.</li>
<li><strong>Static files</strong>A public folder with <code>index.html</code>, caching and range requests.</li>
<li><strong>Database</strong>SQLite, PostgreSQL and SQL Server with pooling and transactions.</li>
</ul>

```java
import webapp.*;
import java.util.Map;

public class App {
    public static void main(String[] args) throws Exception {
        new WebServer()
            .staticFiles("public")
            .get("/hello/:name", (req, res) -> res.json(Map.of("hello", req.param("name"))))
            .start(8080);
    }
}
```
