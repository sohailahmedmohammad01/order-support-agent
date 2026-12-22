package dev.ordersupport.orders;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Records what the agent and the support lead did. */
@Component
class ActivityLog {

    private final JdbcClient db;
    private final Clock clock;

    ActivityLog(JdbcClient db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    record Entry(LocalDateTime at, String who, String action, String detail) {}

    void add(String who, String action, String detail) {
        db.sql("INSERT INTO activity (at, who, action, detail) VALUES (?, ?, ?, ?)")
                .params(LocalDateTime.now(clock), who, action,
                        detail.length() <= 500 ? detail : detail.substring(0, 500))
                .update();
    }

    List<Entry> latest() {
        return db.sql("SELECT at, who, action, detail FROM activity ORDER BY id DESC LIMIT 50")
                .query(Entry.class)
                .list();
    }
}
