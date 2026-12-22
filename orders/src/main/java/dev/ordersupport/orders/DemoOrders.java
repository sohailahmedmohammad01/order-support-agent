package dev.ordersupport.orders;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Fills an empty database with made-up orders. Dates are stored as "days ago" so they stay useful. */
@Component
class DemoOrders implements ApplicationRunner {

    private final JdbcClient db;
    private final JsonMapper json;
    private final OrdersProperties properties;
    private final Clock clock;

    DemoOrders(JdbcClient db, JsonMapper json, OrdersProperties properties, Clock clock) {
        this.db = db;
        this.json = json;
        this.properties = properties;
        this.clock = clock;
    }

    record SeedItem(String id, String name, String category, BigDecimal price, Boolean finalSale) {}

    record SeedOrder(
            String id, String customer, int placed, int expected, Integer delivered,
            BigDecimal shipping, String note, List<SeedItem> items) {}

    @Override
    @Transactional
    public void run(ApplicationArguments args) throws IOException {
        if (db.sql("SELECT COUNT(*) FROM orders").query(Integer.class).single() > 0) {
            return;
        }
        List<SeedOrder> seed;
        try (InputStream in = properties.seed().getInputStream()) {
            seed = json.readValue(in, new TypeReference<>() {});
        }
        LocalDate today = LocalDate.now(clock);
        for (SeedOrder order : seed) {
            db.sql("INSERT INTO orders VALUES (?, ?, ?, ?, ?, ?, ?)")
                    .params(order.id(), order.customer(), today.minusDays(order.placed()),
                            today.minusDays(order.expected()),
                            order.delivered() == null ? null : today.minusDays(order.delivered()),
                            order.shipping(), order.note())
                    .update();
            for (SeedItem item : order.items()) {
                db.sql("INSERT INTO items VALUES (?, ?, ?, ?, ?, ?)")
                        .params(item.id(), order.id(), item.name(), item.category(), item.price(),
                                Boolean.TRUE.equals(item.finalSale()))
                        .update();
            }
        }
    }
}
