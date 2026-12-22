package dev.ordersupport.orders;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class RefundService {

    enum Status { WAITING, PAID, REJECTED }

    record Refund(
            long id,
            String customer,
            String orderId,
            String itemId,
            String itemName,
            Reason reason,
            BigDecimal amount,
            String customerMessage,
            Status status,
            LocalDateTime requestedAt,
            String decidedBy) {}

    private static final String SELECT = """
            SELECT r.id, o.customer, o.id AS order_id, i.id AS item_id, i.name AS item_name, r.reason,
                   r.amount, r.customer_message, r.status, r.requested_at, r.decided_by
            FROM refunds r JOIN items i ON i.id = r.item_id JOIN orders o ON o.id = i.order_id
            """;

    private final JdbcClient db;
    private final OrderStore orders;
    private final RefundPolicy policy;
    private final ActivityLog log;
    private final Clock clock;

    RefundService(JdbcClient db, OrderStore orders, RefundPolicy policy, ActivityLog log, Clock clock) {
        this.db = db;
        this.orders = orders;
        this.policy = policy;
        this.log = log;
        this.clock = clock;
    }

    /** What happened to a request: either a refund (new or already there), or why there is none. */
    record Outcome(Refund refund, boolean isNew, RefundPolicy.Decision decision) {}

    Outcome check(String customer, String orderId, String itemId, String itemName, Reason reason) {
        Optional<Order> order = orders.find(customer, orderId);
        Optional<Order.Item> item = order.flatMap(
                o -> o.items().stream().filter(i -> i.id().equals(itemId)).findFirst());
        if (item.isEmpty()) {
            // The same answer whether it doesn't exist or belongs to someone else.
            return new Outcome(null, false, new RefundPolicy.Decision(
                    false, BigDecimal.ZERO, "No such item in this customer's orders."));
        }
        // The AI sometimes picks the number of a different item. Asking for the name too catches that.
        if (!item.get().name().equalsIgnoreCase(itemName.strip())) {
            return new Outcome(null, false, new RefundPolicy.Decision(false, BigDecimal.ZERO,
                    "Item " + itemId + " is " + item.get().name() + ", not " + itemName
                            + ". Use the itemId of the item the customer means."));
        }
        Optional<Refund> existing = ofItem(itemId);
        if (existing.isPresent()) {
            return new Outcome(existing.get(), false, null);
        }
        return new Outcome(null, false,
                policy.check(order.get(), item.get(), reason, LocalDate.now(clock)));
    }

    /** Creates a refund that waits for a person. Asking again returns the same refund. */
    Outcome request(
            String customer, String orderId, String itemId, String itemName, Reason reason, String message) {
        Outcome outcome = check(customer, orderId, itemId, itemName, reason);
        if (outcome.refund() != null || !outcome.decision().allowed()) {
            return outcome;
        }
        try {
            db.sql("""
                    INSERT INTO refunds (item_id, reason, amount, customer_message, status, requested_at)
                    VALUES (?, ?, ?, ?, ?, ?)""")
                    .params(itemId, reason.name(), outcome.decision().amount(),
                            message.length() <= 1000 ? message : message.substring(0, 1000),
                            Status.WAITING.name(), LocalDateTime.now(clock))
                    .update();
        } catch (DuplicateKeyException e) {
            return new Outcome(ofItem(itemId).orElseThrow(), false, null);
        }
        return new Outcome(ofItem(itemId).orElseThrow(), true, null);
    }

    /** Pays or rejects a waiting refund. Returns nothing if it was already decided or doesn't exist. */
    @Transactional
    Optional<Refund> decide(long id, boolean approve, String lead) {
        LocalDateTime now = LocalDateTime.now(clock);
        // The WHERE makes this safe when two people click at the same time: only one of them wins.
        int changed = db.sql("""
                UPDATE refunds SET status = ?, decided_by = ?, decided_at = ?
                WHERE id = ? AND status = 'WAITING'""")
                .params((approve ? Status.PAID : Status.REJECTED).name(), lead, now, id)
                .update();
        if (changed == 0) {
            return Optional.empty();
        }
        Refund refund = db.sql(SELECT + "WHERE r.id = ?").param(id).query(Refund.class).single();
        if (approve) {
            db.sql("INSERT INTO payments (refund_id, amount, paid_at) VALUES (?, ?, ?)")
                    .params(id, refund.amount(), now)
                    .update();
        }
        log.add(lead, approve ? "approve_refund" : "reject_refund",
                "refund " + id + ", " + refund.itemName() + ", " + refund.amount());
        return Optional.of(refund);
    }

    List<Refund> all() {
        return db.sql(SELECT + "ORDER BY r.id DESC").query(Refund.class).list();
    }

    List<Refund> of(String customer) {
        return db.sql(SELECT + "WHERE o.customer = ? ORDER BY r.id DESC")
                .param(customer).query(Refund.class).list();
    }

    private Optional<Refund> ofItem(String itemId) {
        return db.sql(SELECT + "WHERE i.id = ?").param(itemId).query(Refund.class).optional();
    }
}
