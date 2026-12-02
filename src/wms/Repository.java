package wms;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import static wms.Domain.*;

public final class Repository {
    public Product product(Connection c, String sku) throws SQLException {
        try (var s = c.prepareStatement("SELECT p.*, s.on_hand, s.reserved FROM products p JOIN stock s ON p.sku=s.sku WHERE p.sku=? AND p.deleted=FALSE")) {
            s.setString(1, sku);
            try (var r = s.executeQuery()) {
                if (!r.next()) throw new Problem(404, "PRODUCT_NOT_FOUND", sku);
                int available = r.getInt("on_hand") - r.getInt("reserved");
                return new Product(r.getString("sku"), r.getString("name"), r.getInt("threshold"),
                        r.getInt("on_hand"), r.getInt("reserved"), available, available <= r.getInt("threshold"));
            }
        }
    }

    public List<Product> products(Connection c, String query) throws SQLException {
        var result = new ArrayList<Product>();
        try (var s = c.prepareStatement("SELECT sku FROM products WHERE deleted=FALSE AND (LOWER(sku) LIKE ? ESCAPE '!' OR LOWER(name) LIKE ? ESCAPE '!') ORDER BY sku")) {
            s.setString(1, pattern(query));
            s.setString(2, pattern(query));
            try (var r = s.executeQuery()) {
                while (r.next()) result.add(product(c, r.getString(1)));
            }
        }
        return result;
    }

    public Order order(Connection c, long id) throws SQLException {
        try (var s = c.prepareStatement("SELECT * FROM orders WHERE id=?")) {
            s.setLong(1, id);
            try (var r = s.executeQuery()) {
                if (!r.next()) throw new Problem(404, "ORDER_NOT_FOUND");
                var lines = new ArrayList<Line>();
                try (var q = c.prepareStatement("SELECT sku, quantity FROM order_lines WHERE order_id=? ORDER BY sku")) {
                    q.setLong(1, id);
                    try (var rows = q.executeQuery()) {
                        while (rows.next()) lines.add(new Line(rows.getString(1), rows.getInt(2)));
                    }
                }
                return new Order(id, r.getString("status"), r.getInt("version"), r.getString("created_by"), lines);
            }
        }
    }

    private String pattern(String query) {
        return "%" + query.trim().toLowerCase(java.util.Locale.ROOT).replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    }

    private static Long parseNonNegativeLong(String token) {
        if (!token.matches("[0-9]+")) return null;
        try { return Long.parseLong(token); } catch (NumberFormatException e) { return null; }
    }

    public List<Order> orders(Connection c, String query) throws SQLException {
        var result = new ArrayList<Order>();
        String trimmed = query == null ? "" : query.trim();
        var sql = new StringBuilder("SELECT id FROM orders o");
        var params = new ArrayList<Object>();
        if (!trimmed.isEmpty()) {
            Long numeric = parseNonNegativeLong(trimmed);
            String like = pattern(trimmed);
            sql.append(" WHERE LOWER(o.status) LIKE ? ESCAPE '!' OR LOWER(o.created_by) LIKE ? ESCAPE '!'")
               .append(" OR EXISTS (SELECT 1 FROM order_lines l WHERE l.order_id=o.id AND LOWER(l.sku) LIKE ? ESCAPE '!')");
            params.add(like); params.add(like); params.add(like);
            if (numeric != null) { sql.append(" OR o.id=?"); params.add(numeric); }
        }
        sql.append(" ORDER BY id DESC");
        try (var s = c.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) s.setObject(i + 1, params.get(i));
            try (var r = s.executeQuery()) {
                while (r.next()) result.add(order(c, r.getLong(1)));
            }
        }
        return result;
    }

    public List<Movement> movements(Connection c, String query) throws SQLException {
        var result = new ArrayList<Movement>();
        String trimmed = query == null ? "" : query.trim();
        String[] tokens = trimmed.isEmpty() ? new String[0] : trimmed.split("\\s+");
        var sql = new StringBuilder("SELECT * FROM movements");
        var clauses = new ArrayList<String>();
        var params = new ArrayList<Object>();
        for (String token : tokens) {
            Long numeric = parseNonNegativeLong(token);
            String like = pattern(token);
            var part = new StringBuilder("(LOWER(sku) LIKE ? ESCAPE '!' OR LOWER(type) LIKE ? ESCAPE '!' OR LOWER(actor) LIKE ? ESCAPE '!'");
            params.add(like); params.add(like); params.add(like);
            if (numeric == null) {
                part.append(" OR LOWER(CAST(created_at AS VARCHAR)) LIKE ? ESCAPE '!'");
                params.add(like);
            } else {
                part.append(" OR id=? OR order_id=?");
                params.add(numeric); params.add(numeric);
                if (numeric <= Integer.MAX_VALUE) { part.append(" OR quantity=?"); params.add(numeric.intValue()); }
                if (token.length() == 4) { part.append(" OR CAST(created_at AS VARCHAR) LIKE ?"); params.add(token + "-%"); }
            }
            part.append(")");
            clauses.add(part.toString());
        }
        if (!clauses.isEmpty()) sql.append(" WHERE ").append(String.join(" AND ", clauses));
        sql.append(" ORDER BY id DESC");
        try (var s = c.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) s.setObject(i + 1, params.get(i));
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    long id = r.getLong("order_id");
                    Long orderId = r.wasNull() ? null : id;
                    result.add(new Movement(r.getLong("id"), r.getString("sku"), r.getString("type"),
                            r.getInt("quantity"), orderId, r.getString("actor"), r.getString("created_at")));
                }
            }
        }
        return result;
    }

    public void movement(Connection c, String sku, String type, int quantity, Long orderId, String actor) throws SQLException {
        try (var s = c.prepareStatement("INSERT INTO movements(sku,type,quantity,order_id,actor) VALUES(?,?,?,?,?)")) {
            s.setString(1, sku);
            s.setString(2, type);
            s.setInt(3, quantity);
            s.setObject(4, orderId);
            s.setString(5, actor);
            s.executeUpdate();
        }
    }
}
