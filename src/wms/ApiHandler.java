package wms;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import static wms.Domain.*;

public final class ApiHandler implements HttpHandler {
    private final Auth auth;
    private final InventoryService service;
    private final Gson gson = new Gson();
    private final int port;

    public ApiHandler(Auth auth, InventoryService service, int port) {
        this.auth = auth; this.service = service; this.port = port;
    }

    private String token(HttpExchange exchange) {
        String cookie = exchange.getRequestHeaders().getFirst("Cookie");
        if (cookie != null) for (String part : cookie.split(";")) {
            if (part.trim().startsWith("session=")) return part.trim().substring(8);
        }
        return null;
    }

    @Override
    public void handle(HttpExchange x) throws IOException {
        try {
            String path = x.getRequestURI().getPath();
            String method = x.getRequestMethod();
            if (!path.startsWith("/api/")) { staticFile(x, path, method); return; }
            if (!method.equals("GET") && !method.equals("POST")) throw new Problem(405, "METHOD_NOT_ALLOWED");
            if (method.equals("POST")) {
                String origin = x.getRequestHeaders().getFirst("Origin");
                if (origin != null && !origin.equals("http://127.0.0.1:" + port) && !origin.equals("http://localhost:" + port)) {
                    throw new Problem(403, "INVALID_ORIGIN");
                }
                String contentType = x.getRequestHeaders().getFirst("Content-Type");
                if (contentType == null || !contentType.toLowerCase(java.util.Locale.ROOT).startsWith("application/json")) throw new Problem(415, "JSON_REQUIRED");
            }
            JsonObject body = new JsonObject();
            if (method.equals("POST")) {
                byte[] bytes = x.getRequestBody().readNBytes(65537);
                if (bytes.length > 65536) throw new Problem(413, "REQUEST_TOO_LARGE");
                try {
                    var json = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
                    if (!json.isJsonObject()) throw new IllegalArgumentException();
                    body = json.getAsJsonObject();
                } catch (RuntimeException e) { throw new Problem(400, "INVALID_JSON"); }
            }
            if (path.equals("/api/login") && method.equals("POST")) {
                String username = InventoryService.text(body, "username");
                String password = InventoryService.text(body, "password");
                if (username.length() > 40 || password.length() > 200) throw new Problem(400, "INVALID_CREDENTIALS");
                String token = auth.login(username, password);
                x.getResponseHeaders().add("Set-Cookie", "session=" + token + "; HttpOnly; SameSite=Strict; Path=/");
                send(x, 200, auth.actor(token)); return;
            }
            if (path.equals("/api/logout") && method.equals("POST")) {
                auth.logout(token(x));
                x.getResponseHeaders().add("Set-Cookie", "session=; Max-Age=0; HttpOnly; SameSite=Strict; Path=/");
                send(x, 200, Map.of("signedOut", true)); return;
            }
            Actor actor = auth.actor(token(x));
            if (method.equals("GET")) {
                Object result = switch (path) {
                    case "/api/me" -> actor;
                    case "/api/products" -> service.products(param(x, "q"));
                    case "/api/orders" -> service.orders(param(x, "q"));
                    case "/api/movements" -> service.movements(param(x, "q"));
                    default -> throw new Problem(404, "NOT_FOUND");
                };
                send(x, 200, result);
            } else {
                String expectedActor = x.getRequestHeaders().getFirst("X-Expected-Actor");
                if (expectedActor != null && !expectedActor.isBlank() && !expectedActor.equals(actor.username())) {
                    throw new Problem(409, "ACCOUNT_CHANGED");
                }
                String operation = path.substring(5);
                if (!operation.matches("products|products/delete|receipts|stock/delete|orders|orders/[0-9]+/(dispatch|cancel)")) throw new Problem(404, "NOT_FOUND");
                send(x, 201, service.write(actor, operation, body, x.getRequestHeaders().getFirst("Idempotency-Key")));
            }
        } catch (Problem e) {
            send(x, e.status, e.sku == null ? Map.of("error", e.code) : Map.of("error", e.code, "sku", e.sku));
        }
        catch (Exception e) {
            System.err.println("Request failed: " + e.getClass().getSimpleName());
            send(x, 500, Map.of("error", "INTERNAL_ERROR"));
        } finally { x.close(); }
    }

    private String param(HttpExchange x, String name) {
        String query = x.getRequestURI().getRawQuery();
        String prefix = name + "=";
        if (query != null) for (String part : query.split("&")) {
            if (part.startsWith(prefix)) {
                try { return URLDecoder.decode(part.substring(prefix.length()), StandardCharsets.UTF_8); }
                catch (IllegalArgumentException e) { throw new Problem(400, "INVALID_QUERY"); }
            }
        }
        return "";
    }

    private void send(HttpExchange x, int status, Object value) throws IOException {
        byte[] bytes = gson.toJson(value).getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        x.getResponseHeaders().set("Cache-Control", "no-store");
        x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        x.sendResponseHeaders(status, bytes.length);
        x.getResponseBody().write(bytes);
    }

    private void staticFile(HttpExchange x, String path, String method) throws IOException {
        if (!method.equals("GET")) throw new Problem(405, "METHOD_NOT_ALLOWED");
        String file = switch (path) { case "/", "/index.html" -> "index.html"; case "/app.js" -> "app.js"; case "/style.css" -> "style.css"; default -> throw new Problem(404, "NOT_FOUND"); };
        byte[] bytes = Files.readAllBytes(Path.of("web", file));
        String type = file.endsWith(".js") ? "text/javascript" : file.endsWith(".css") ? "text/css" : "text/html";
        x.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        x.getResponseHeaders().set("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'; form-action 'self'; base-uri 'none'");
        x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        x.sendResponseHeaders(200, bytes.length); x.getResponseBody().write(bytes);
    }
}
