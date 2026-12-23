# A small web server library for Java

No dependencies, one jar. Add it to the classpath, write a `main` method and run it with `java`.

<p class="actions"><a class="button" href="https://github.com/Akicou/webApplicationJava/releases/latest">Download</a> <a href="#getting-started">Getting started</a> <a href="https://github.com/Akicou/webApplicationJava">Source</a></p>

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
