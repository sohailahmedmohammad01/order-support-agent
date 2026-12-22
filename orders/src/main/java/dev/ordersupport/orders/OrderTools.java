package dev.ordersupport.orders;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.core.io.ClassPathResource;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * The tools the AI can use, over MCP. The customer always comes from the signed token, never from the
 * AI. There is no tool that approves or pays a refund.
 */
@Component
class OrderTools {

    private static final String CURRENCY = "USD";
    private static final String REASON =
            "DAMAGED (broken or faulty), WRONG_ITEM (not what was ordered), NOT_ARRIVED, or CHANGED_MIND";

    private final OrderStore orders;
    private final RefundService refunds;
    private final ActivityLog log;
    private final Clock clock;
    private final String policy;

    OrderTools(OrderStore orders, RefundService refunds, ActivityLog log, Clock clock) throws IOException {
        this.orders = orders;
        this.refunds = refunds;
        this.log = log;
        this.clock = clock;
        this.policy = new ClassPathResource("refund-policy.md").getContentAsString(StandardCharsets.UTF_8);
    }

    record ItemView(String itemId, String name, BigDecimal price, boolean finalSale) {}

    record OrderView(
            String orderId, String status, String placedOn, String expectedOn, String deliveredOn,
            BigDecimal shipping, String noteWrittenByCustomer, List<ItemView> items) {}

    record Orders(String today, String currency, List<OrderView> orders) {}

    record Policy(String policy) {}

    record RefundAnswer(
            String result, BigDecimal amount, String currency, String explanation, Long refundId) {}

    @McpTool(name = "list_orders",
            description = "All orders of the signed-in customer, with their items, dates and delivery status.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, destructiveHint = false))
    Orders listOrders() {
        log.add(customer(), "list_orders", "");
        LocalDate today = LocalDate.now(clock);
        return new Orders(today.toString(), CURRENCY,
                orders.of(customer()).stream().map(order -> view(order, today)).toList());
    }

    @McpTool(name = "get_refund_policy",
            description = "The shop's refund policy. Use it for general questions about refunds.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, destructiveHint = false))
    Policy getRefundPolicy() {
        log.add(customer(), "get_refund_policy", "");
        return new Policy(policy);
    }

    /** Whether the customer asked for the refund or only asked about it. */
    enum Action { REQUEST, CHECK_ONLY }

    @McpTool(name = "refund_item",
            description = "Requests a refund for one item, or only checks if one is possible. The shop "
                    + "applies its policy and works out the amount, then a person decides. Needs a reason "
                    + "from the customer. For several items, call it once for each.",
            annotations = @McpTool.McpAnnotations(destructiveHint = false, idempotentHint = true))
    RefundAnswer refundItem(
            @McpToolParam(description = "First, in one short sentence: which item the customer means and "
                    + "what they say happened to it") String whatHappened,
            @McpToolParam(description = "The name of that item in list_orders") String itemName,
            @McpToolParam(description = "The itemId of that item") String itemId,
            @McpToolParam(description = "The orderId it belongs to") String orderId,
            @McpToolParam(description = REASON) Reason reason,
            @McpToolParam(description = "REQUEST if the customer asks for a refund or their money back. "
                    + "CHECK_ONLY if they only ask whether it would be possible") Action action,
            @McpToolParam(description = "The customer's own words, added by the agent's code")
            String customerMessage) {
        RefundService.Outcome outcome = action == Action.REQUEST
                ? refunds.request(customer(), orderId, itemId, itemName, reason, customerMessage)
                : refunds.check(customer(), orderId, itemId, itemName, reason);
        RefundAnswer answer = answer(outcome);
        log.add(customer(), action == Action.REQUEST ? "request_refund" : "check_refund",
                "order " + orderId + ", item " + itemId + ", " + reason + ": " + answer.result());
        return answer;
    }

    private static RefundAnswer answer(RefundService.Outcome outcome) {
        if (outcome.refund() != null) {
            RefundService.Refund refund = outcome.refund();
            return new RefundAnswer(refund.status().name(), refund.amount(), CURRENCY, switch (refund.status()) {
                case WAITING -> outcome.isNew()
                        ? "Requested. It is not approved yet: a person will decide."
                        : "Already requested. A person will decide.";
                case PAID -> "This item was already refunded.";
                case REJECTED -> "A person already rejected this refund.";
            }, refund.id());
        }
        return new RefundAnswer(outcome.decision().allowed() ? "ALLOWED" : "NOT_ALLOWED",
                outcome.decision().amount(), CURRENCY, outcome.decision().explanation(), null);
    }

    private static OrderView view(Order order, LocalDate today) {
        return new OrderView(order.id(), order.status(today), order.placedOn().toString(),
                order.expectedOn().toString(),
                order.deliveredOn() == null ? null : order.deliveredOn().toString(),
                order.shipping(), order.note(),
                order.items().stream()
                        .map(i -> new ItemView(i.id(), i.name(), i.price(), i.finalSale())).toList());
    }

    private static String customer() {
        return SecurityContextHolder.getContext().getAuthentication().getName();
    }
}
