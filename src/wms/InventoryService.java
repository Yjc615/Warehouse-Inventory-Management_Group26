package wms;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeSet;
import static wms.Domain.*;

public final class InventoryService {
    private final Database db;
    private final Repository repository = new Repository();
    private final Gson gson = new Gson();

    public InventoryService(Database db) { this.db = db; }

    private static String validateQuery(String query) {
        String value = query == null ? "" : query.trim();
        if (value.length() > 100) throw new Problem(400, "INVALID_QUERY");
        return value;
    }

    private static String validateTokenQuery(String query) {
        String value = validateQuery(query);
        if (!value.isEmpty() && value.split("\\s+").length > 8) throw new Problem(400, "INVALID_QUERY");
        return value;
    }

    public List<Product> products(String query) throws Exception {
        String clean = validateQuery(query);
        return db.inTransaction(c -> repository.products(c, clean));
    }
    public List<Order> orders(String query) throws Exception {
        String clean = validateQuery(query);
        return db.inTransaction(c -> repository.orders(c, clean));
    }
    public List<Movement> movements(String query) throws Exception {
        String clean = validateTokenQuery(query);
        return db.inTransaction(c -> repository.movements(c, clean));
    }

    public static String text(JsonObject body, String name) {
        if (!body.has(name) || !body.get(name).isJsonPrimitive() || !body.getAsJsonPrimitive(name).isString()) {
            throw new Problem(400, "INVALID_" + name.toUpperCase(java.util.Locale.ROOT));
        }
        String value = body.get(name).getAsString().trim();
        if (value.isEmpty()) throw new Problem(400, "INVALID_" + name.toUpperCase(java.util.Locale.ROOT));
        return value;
    }

    public static int integer(JsonObject body, String name, int minimum) {
        try {
            var value = body.get(name);
            if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) throw new ArithmeticException();
            int number = value.getAsBigDecimal().intValueExact();
            if (number < minimum || number > 1000000000) throw new ArithmeticException();
            return number;
        } catch (RuntimeException e) { throw new Problem(400, "INVALID_" + name.toUpperCase(java.util.Locale.ROOT)); }
    }

    private String sku(JsonObject body) {
        String value = text(body, "sku");
        if (!value.matches("[A-Z0-9][A-Z0-9_-]{0,39}")) throw new Problem(400, "INVALID_SKU");
        return value;
    }

    private JsonElement canonical(JsonElement element) {
        if (element.isJsonObject()) {
            var sorted = new JsonObject();
            var obj = element.getAsJsonObject();
            for (String k : new TreeSet<>(obj.keySet())) sorted.add(k, canonical(obj.get(k)));
            return sorted;
        }
        if (element.isJsonArray()) {
            var arr = new JsonArray();
            for (var item : element.getAsJsonArray()) arr.add(canonical(item));
            return arr;
        }
        return element;
    }

    public Reply write(Actor actor, String operation, JsonObject body, String key) throws Exception {
        Auth.require(actor, operation.equals("products") || operation.equals("products/delete") ? "MANAGER" : "CLERK");
        if (key == null || !key.matches("[A-Za-z0-9_-]{1,80}")) throw new Problem(400, "INVALID_REQUEST_KEY");
        var sha = MessageDigest.getInstance("SHA-256");
        String hash = HexFormat.of().formatHex(sha.digest(gson.toJson(canonical(body)).getBytes(StandardCharsets.UTF_8)));
        String legacyHash = HexFormat.of().formatHex(sha.digest(gson.toJson(body).getBytes(StandardCharsets.UTF_8)));
        return db.inTransaction(c -> {
            try (var s = c.prepareStatement("SELECT request_hash,response_json FROM idempotency WHERE actor=? AND operation=? AND request_key=?")) {
                s.setString(1, actor.username()); s.setString(2, operation); s.setString(3, key);
                try (var r = s.executeQuery()) {
                    if (r.next()) {
                        String stored = r.getString(1);
                        if (!hash.equals(stored) && !legacyHash.equals(stored)) throw new Problem(409, "KEY_REUSED_WITH_DIFFERENT_CONTENT");
                        return gson.fromJson(r.getString(2), Reply.class);
                    }
                }
            }
            Reply result;
            if (operation.equals("products")) result = createProduct(c, body);
            else if (operation.equals("products/delete")) result = deleteProduct(c, body);
            else if (operation.equals("receipts")) result = receive(c, actor, body);
            else if (operation.equals("stock/delete")) result = deleteStock(c, actor, body);
            else if (operation.equals("orders")) result = reserve(c, actor, body);
            else result = transition(c, actor, operation, body);
            try (var s = c.prepareStatement("INSERT INTO idempotency VALUES(?,?,?,?,?)")) {
                s.setString(1, actor.username()); s.setString(2, operation); s.setString(3, key);
                s.setString(4, hash); s.setString(5, gson.toJson(result)); s.executeUpdate();
            }
            return result;
        });
    }

    private Reply createProduct(Connection c, JsonObject body) throws Exception {
        String sku = sku(body), name = text(body, "name");
        int threshold = integer(body, "threshold", 0);
        if (name.length() > 100) throw new Problem(400, "INVALID_NAME");
        try (var s = c.prepareStatement("SELECT sku FROM products WHERE sku=?")) {
            s.setString(1, sku);
            try (var r = s.executeQuery()) { if (r.next()) throw new Problem(409, "SKU_EXISTS"); }
        }
        try (var s = c.prepareStatement("INSERT INTO products(sku,name,threshold) VALUES(?,?,?)")) {
            s.setString(1, sku); s.setString(2, name); s.setInt(3, threshold); s.executeUpdate();
        }
        try (var s = c.prepareStatement("INSERT INTO stock(sku) VALUES(?)")) { s.setString(1, sku); s.executeUpdate(); }
        return new Reply(repository.product(c, sku), null);
    }

    private Reply deleteProduct(Connection c, JsonObject body) throws Exception {
        String sku = sku(body);
        Product product = repository.product(c, sku);
        if (product.onHand() != 0) throw new Problem(409, "PRODUCT_HAS_STOCK");
        try (var s = c.prepareStatement("UPDATE products SET deleted=TRUE WHERE sku=?")) {
            s.setString(1, sku); s.executeUpdate();
        }
        return new Reply(product, null);
    }

    private Reply receive(Connection c, Actor actor, JsonObject body) throws Exception {
        String sku = sku(body);
        int quantity = integer(body, "quantity", 1);
        Product product = repository.product(c, sku);
        if ((long) product.onHand() + quantity > 1000000000) throw new Problem(400, "STOCK_LIMIT");
        try (var s = c.prepareStatement("UPDATE stock SET on_hand=on_hand+? WHERE sku=?")) {
            s.setInt(1, quantity); s.setString(2, sku); s.executeUpdate();
        }
        repository.movement(c, sku, "RECEIPT", quantity, null, actor.username());
        return new Reply(repository.product(c, sku), null);
    }

    private Reply deleteStock(Connection c, Actor actor, JsonObject body) throws Exception {
        String sku = sku(body);
        int quantity = integer(body, "quantity", 1);
        Product product = repository.product(c, sku);
        if (quantity > product.available()) throw new Problem(409, "INSUFFICIENT_AVAILABLE_STOCK");
        try (var s = c.prepareStatement("UPDATE stock SET on_hand=on_hand-? WHERE sku=?")) {
            s.setInt(1, quantity); s.setString(2, sku); s.executeUpdate();
        }
        repository.movement(c, sku, "DELETE", quantity, null, actor.username());
        return new Reply(repository.product(c, sku), null);
    }

    private Reply reserve(Connection c, Actor actor, JsonObject body) throws Exception {
        if (!body.has("lines") || !body.get("lines").isJsonArray()) throw new Problem(400, "INVALID_LINES");
        var array = body.getAsJsonArray("lines");
        if (array.size() < 1 || array.size() > 20) throw new Problem(400, "INVALID_LINES");
        var lines = new ArrayList<Line>();
        var skus = new HashSet<String>();
        for (var element : array) {
            if (!element.isJsonObject()) throw new Problem(400, "INVALID_LINES");
            JsonObject line = element.getAsJsonObject();
            String sku = sku(line);
            int quantity = integer(line, "quantity", 1);
            if (!skus.add(sku)) throw new Problem(400, "DUPLICATE_SKU", sku);
            if (repository.product(c, sku).available() < quantity) throw new Problem(409, "INSUFFICIENT_STOCK", sku);
            lines.add(new Line(sku, quantity));
        }
        lines.sort(Comparator.comparing(Line::sku));
        long id;
        try (var s = c.prepareStatement("INSERT INTO orders(status,version,created_by) VALUES('RESERVED',1,?)", Statement.RETURN_GENERATED_KEYS)) {
            s.setString(1, actor.username()); s.executeUpdate();
            try (var r = s.getGeneratedKeys()) { r.next(); id = r.getLong(1); }
        }
        for (Line line : lines) {
            try (var s = c.prepareStatement("INSERT INTO order_lines VALUES(?,?,?)")) {
                s.setLong(1, id); s.setString(2, line.sku()); s.setInt(3, line.quantity()); s.executeUpdate();
            }
            try (var s = c.prepareStatement("UPDATE stock SET reserved=reserved+? WHERE sku=?")) {
                s.setInt(1, line.quantity()); s.setString(2, line.sku()); s.executeUpdate();
            }
            repository.movement(c, line.sku(), "RESERVE", line.quantity(), id, actor.username());
        }
        return new Reply(null, repository.order(c, id));
    }

    private Reply transition(Connection c, Actor actor, String operation, JsonObject body) throws Exception {
        String[] parts = operation.split("/");
        if (parts.length != 3 || !parts[0].equals("orders") || !(parts[2].equals("dispatch") || parts[2].equals("cancel"))) {
            throw new Problem(404, "NOT_FOUND");
        }
        long id;
        try { id = Long.parseLong(parts[1]); } catch (NumberFormatException e) { throw new Problem(400, "INVALID_ORDER_ID"); }
        Order order = repository.order(c, id);
        int version = integer(body, "version", 1);
        if (!order.status().equals("RESERVED")) throw new Problem(409, "ORDER_FINAL");
        if (order.version() != version) throw new Problem(409, "STALE_VERSION");
        boolean dispatch = parts[2].equals("dispatch");
        for (Line line : order.lines()) {
            String sql = dispatch ? "UPDATE stock SET on_hand=on_hand-?,reserved=reserved-? WHERE sku=?" : "UPDATE stock SET reserved=reserved-? WHERE sku=?";
            try (var s = c.prepareStatement(sql)) {
                s.setInt(1, line.quantity());
                if (dispatch) { s.setInt(2, line.quantity()); s.setString(3, line.sku()); }
                else s.setString(2, line.sku());
                s.executeUpdate();
            }
            repository.movement(c, line.sku(), dispatch ? "DISPATCH" : "CANCEL", line.quantity(), id, actor.username());
        }
        try (var s = c.prepareStatement("UPDATE orders SET status=?,version=version+1 WHERE id=?")) {
            s.setString(1, dispatch ? "DISPATCHED" : "CANCELLED"); s.setLong(2, id); s.executeUpdate();
        }
        return new Reply(null, repository.order(c, id));
    }
}
