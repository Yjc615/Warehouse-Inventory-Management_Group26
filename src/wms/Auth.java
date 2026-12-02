package wms;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import static wms.Domain.*;

public final class Auth {
    private final Database db;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final byte[] dummySalt = new byte[16];
    private final String dummyHash;
    private record Session(Actor actor, long expiresAt) {}

    public Auth(Database db) throws Exception {
        this.db = db;
        random.nextBytes(dummySalt);
        this.dummyHash = hash("placeholder", dummySalt);
        for (String role : new String[]{"VIEWER", "CLERK", "MANAGER"}) {
            String user = role.toLowerCase(java.util.Locale.ROOT);
            String password = switch (role) {
                case "VIEWER" -> "ViewerG26!";
                case "CLERK" -> "ClerkG26@";
                default -> "ManagerG26#";
            };
            db.inTransaction(c -> {
                byte[] salt = new byte[16];
                random.nextBytes(salt);
                try (var s = c.prepareStatement("MERGE INTO users (username, role, salt, password_hash) KEY(username) VALUES(?,?,?,?)")) {
                    s.setString(1, user);
                    s.setString(2, role);
                    s.setString(3, Base64.getEncoder().encodeToString(salt));
                    s.setString(4, hash(password, salt));
                    s.executeUpdate();
                }
                return null;
            });
        }
    }

    private String hash(String password, byte[] salt) throws Exception {
        var spec = new PBEKeySpec(password.toCharArray(), salt, 120000, 256);
        try {
            return Base64.getEncoder().encodeToString(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded());
        } finally { spec.clearPassword(); }
    }

    public String login(String username, String password) throws Exception {
        record Credentials(String role, byte[] salt, String passwordHash) {}
        Credentials creds = db.inTransaction(c -> {
            try (var s = c.prepareStatement("SELECT role, salt, password_hash FROM users WHERE username=?")) {
                s.setString(1, username);
                try (var r = s.executeQuery()) {
                    if (!r.next()) return null;
                    return new Credentials(r.getString("role"), Base64.getDecoder().decode(r.getString("salt")), r.getString("password_hash"));
                }
            }
        });
        byte[] salt = creds != null ? creds.salt() : dummySalt;
        String expectedHash = creds != null ? creds.passwordHash() : dummyHash;
        boolean matches = MessageDigest.isEqual(
                hash(password, salt).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                expectedHash.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        if (creds == null || !matches) {
            throw new Problem(401, "INVALID_CREDENTIALS");
        }
        Actor actor = new Actor(username, creds.role());
        sessions.entrySet().removeIf(e -> e.getValue().expiresAt() < System.currentTimeMillis());
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        sessions.put(token, new Session(actor, System.currentTimeMillis() + 3600000));
        return token;
    }

    public Actor actor(String token) {
        Session session = token == null ? null : sessions.get(token);
        if (session == null || session.expiresAt() < System.currentTimeMillis()) {
            if (token != null) sessions.remove(token);
            throw new Problem(401, "SIGN_IN_REQUIRED");
        }
        return session.actor();
    }

    public void logout(String token) { if (token != null) sessions.remove(token); }

    public static void require(Actor actor, String minimum) {
        int rank = switch (actor.role()) { case "MANAGER" -> 2; case "CLERK" -> 1; default -> 0; };
        int needed = minimum.equals("MANAGER") ? 2 : 1;
        if (rank < needed) throw new Problem(403, "FORBIDDEN");
    }
}
