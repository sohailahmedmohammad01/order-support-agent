package dev.ordersupport.orders;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Reads orders. Every query needs the customer, so nobody can read someone else's order. */
@Repository
class OrderStore {

    private final JdbcClient db;

    OrderStore(JdbcClient db) {
        this.db = db;
    }

    List<Order> of(String customer) {
        return db.sql("SELECT * FROM orders WHERE customer = ? ORDER BY placed_on DESC, id")
                .param(customer)
                .query((row, n) -> new Order(
                        row.getString("id"),
                        row.getString("customer"),
                        row.getObject("placed_on", LocalDate.class),
                        row.getObject("expected_on", LocalDate.class),
                        row.getObject("delivered_on", LocalDate.class),
                        row.getBigDecimal("shipping"),
                        row.getString("note"),
                        items(row.getString("id"))))
                .list();
    }

    Optional<Order> find(String customer, String orderId) {
        return of(customer).stream().filter(order -> order.id().equals(orderId)).findFirst();
    }

    private List<Order.Item> items(String orderId) {
        return db.sql("SELECT id, name, category, price, final_sale FROM items WHERE order_id = ? ORDER BY id")
                .param(orderId)
                .query(Order.Item.class)
                .list();
    }
}
