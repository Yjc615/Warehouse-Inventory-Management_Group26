package wms;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class Main implements AutoCloseable {
    private final Database db;
    private final HttpServer server;
    private final ExecutorService workers = Executors.newFixedThreadPool(8);

    public Main(String databaseUrl, int port) throws Exception {
        db = new Database(databaseUrl);
        var auth = new Auth(db);
        var service = new InventoryService(db);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", new ApiHandler(auth, service, server.getAddress().getPort()));
        server.setExecutor(workers);
        server.start();
    }

    public int port() { return server.getAddress().getPort(); }

    @Override
    public void close() throws Exception {
        server.stop(0); workers.shutdownNow(); db.close();
    }

    public static void main(String[] args) throws Exception {
        Files.createDirectories(Path.of("data"));
        String url = args.length > 0 ? args[0] : "jdbc:h2:./data/warehouse";
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 8080;
        Main app = new Main(url, port);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { app.close(); } catch (Exception e) { System.err.println("Database close failed."); }
        }));
        System.out.println("Warehouse Inventory running at http://127.0.0.1:" + app.port());
    }
}
