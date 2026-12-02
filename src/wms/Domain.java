package wms;

import java.util.List;

public final class Domain {
    private Domain() {}

    public record Actor(String username, String role) {}
    public record Product(String sku, String name, int threshold, int onHand, int reserved,
                          int available, boolean lowStock) {}
    public record Line(String sku, int quantity) {}
    public record Order(long id, String status, int version, String createdBy, List<Line> lines) {}
    public record Movement(long id, String sku, String type, int quantity, Long orderId,
                           String actor, String createdAt) {}
    public record Reply(Product product, Order order) {}

    public static final class Problem extends RuntimeException {
        public final int status;
        public final String code;
        public final String sku;

        public Problem(int status, String code) {
            this(status, code, null);
        }

        public Problem(int status, String code, String sku) {
            super(code);
            this.status = status;
            this.code = code;
            this.sku = sku;
        }
    }
}
