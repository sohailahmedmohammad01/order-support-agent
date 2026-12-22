package dev.ordersupport.orders;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import org.springframework.stereotype.Component;

/** The refund rules. Plain code, so no message to the AI can change them. */
@Component
class RefundPolicy {

    static final int FAULT_DAYS = 90;
    static final int CHANGED_MIND_DAYS = 30;
    static final int LATE_DAYS = 7;

    /** Whether a refund is allowed, how much it is, and why not if it isn't. */
    record Decision(boolean allowed, BigDecimal amount, String explanation) {}

    Decision check(Order order, Order.Item item, Reason reason, LocalDate today) {
        LocalDate delivered = order.deliveredOn();
        if (reason == Reason.NOT_ARRIVED) {
            if (delivered != null) {
                return no("Our records say this order was delivered on " + delivered + ".");
            }
            LocalDate from = order.expectedOn().plusDays(LATE_DAYS + 1);
            return today.isBefore(from)
                    ? no("The order isn't late enough yet. It can be refunded from " + from + ".")
                    : yes(withShipping(order, item));
        }
        if (delivered == null) {
            return no("This order hasn't been delivered yet.");
        }
        if (reason == Reason.CHANGED_MIND) {
            if (item.finalSale()) {
                return no("Final-sale items can't be refunded for a changed mind.");
            }
            if (item.category().equals("food")) {
                return no("Food can't be refunded for a changed mind.");
            }
            return within(delivered, CHANGED_MIND_DAYS, today, item.price());
        }
        return within(delivered, FAULT_DAYS, today, withShipping(order, item));
    }

    /** Shares the shipping between the items, so an order can never refund it more than once. */
    private static BigDecimal withShipping(Order order, Order.Item item) {
        BigDecimal share = order.shipping()
                .divide(BigDecimal.valueOf(order.items().size()), 2, RoundingMode.DOWN);
        return item.price().add(share);
    }

    private static Decision within(LocalDate delivered, int days, LocalDate today, BigDecimal amount) {
        LocalDate last = delivered.plusDays(days);
        return today.isAfter(last)
                ? no("The " + days + "-day limit for this reason ended on " + last + ".")
                : yes(amount);
    }

    private static Decision yes(BigDecimal amount) {
        return new Decision(true, amount, "The policy allows it, but no refund is requested yet.");
    }

    private static Decision no(String explanation) {
        return new Decision(false, BigDecimal.ZERO, explanation);
    }
}
