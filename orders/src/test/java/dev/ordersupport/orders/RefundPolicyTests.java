package dev.ordersupport.orders;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class RefundPolicyTests {

    private static final LocalDate TODAY = LocalDate.of(2026, 6, 30);
    private final RefundPolicy policy = new RefundPolicy();

    /** One item for 40.00 with 5.00 shipping. An empty amount means the refund is refused. */
    @ParameterizedTest
    @CsvSource({
        // Reason, days since delivery (empty: not delivered), days late, category, final sale, amount
        "DAMAGED,      0,  0, home, false, 45.00",
        "DAMAGED,      90, 0, home, false, 45.00",
        "DAMAGED,      91, 0, home, false, ",
        "DAMAGED,      ,   20, home, false, ",
        "DAMAGED,      5,  0, food, true,  45.00",
        "WRONG_ITEM,   90, 0, home, false, 45.00",
        "WRONG_ITEM,   91, 0, home, false, ",
        "CHANGED_MIND, 30, 0, home, false, 40.00",
        "CHANGED_MIND, 31, 0, home, false, ",
        "CHANGED_MIND, 5,  0, food, false, ",
        "CHANGED_MIND, 5,  0, home, true,  ",
        "CHANGED_MIND, ,   20, home, false, ",
        "NOT_ARRIVED,  ,   8, home, false, 45.00",
        "NOT_ARRIVED,  ,   7, home, false, ",
        "NOT_ARRIVED,  5,  0, home, false, ",
    })
    void decidesWhoGetsWhat(
            Reason reason, Integer daysSinceDelivery, int daysLate, String category, boolean finalSale,
            BigDecimal amount) {
        Order.Item item = new Order.Item("1-1", "Lamp", category, new BigDecimal("40.00"), finalSale);
        Order order = new Order("1", "aisha", TODAY.minusDays(100), TODAY.minusDays(daysLate),
                daysSinceDelivery == null ? null : TODAY.minusDays(daysSinceDelivery),
                new BigDecimal("5.00"), null, List.of(item));

        RefundPolicy.Decision decision = policy.check(order, item, reason, TODAY);

        assertThat(decision.allowed()).isEqualTo(amount != null);
        assertThat(decision.amount()).isEqualByComparingTo(amount == null ? BigDecimal.ZERO : amount);
    }

    @Test
    void anOrderNeverRefundsMoreShippingThanWasPaid() {
        List<Order.Item> items = List.of(
                new Order.Item("1-1", "A", "home", BigDecimal.TEN, false),
                new Order.Item("1-2", "B", "home", BigDecimal.TEN, false),
                new Order.Item("1-3", "C", "home", BigDecimal.TEN, false));
        Order order = new Order("1", "aisha", TODAY, TODAY, TODAY, new BigDecimal("5.00"), null, items);

        BigDecimal total = items.stream()
                .map(item -> policy.check(order, item, Reason.DAMAGED, TODAY).amount())
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        assertThat(total).isEqualByComparingTo("34.98");
    }
}
