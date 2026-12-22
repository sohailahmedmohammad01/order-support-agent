package dev.ordersupport.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Uses the service from the outside, the way the agent and the web page do. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OrdersTests {

    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired JdbcClient db;
    @Autowired RefundService refunds;

    private String aisha;
    private String ben;
    private String lead;

    @BeforeEach
    void start() throws Exception {
        db.sql("DELETE FROM payments").update();
        db.sql("DELETE FROM refunds").update();
        aisha = login("aisha");
        ben = login("ben");
        lead = login("lead");
    }

    @Test
    void theAiHasNoToolThatApprovesOrPays() throws Exception {
        JsonNode tools = mcp(aisha, "tools/list", Map.of()).get("result").get("tools");
        assertThat(tools.valueStream().map(tool -> tool.get("name").asString()))
                .containsExactlyInAnyOrder("list_orders", "get_refund_policy", "refund_item");
    }

    @Test
    void onlyACustomerCanUseTheTools() throws Exception {
        assertThat(mcpStatus(null)).isEqualTo(401);
        assertThat(mcpStatus("not-a-token")).isEqualTo(401);
        assertThat(mcpStatus(lead)).isEqualTo(403);
        assertThat(mcpStatus(aisha)).isEqualTo(200);
    }

    @Test
    void customersSeeOnlyTheirOwnOrders() throws Exception {
        assertThat(ids(aisha)).containsExactly("1002", "1001", "1003");
        assertThat(ids(ben)).containsExactly("1004", "1005", "1006");
    }

    @Test
    void someoneElsesItemLooksLikeItDoesNotExist() throws Exception {
        JsonNode others = refund(ben, "REQUEST", "1001", "1001-1", "DAMAGED");
        JsonNode missing = refund(ben, "REQUEST", "9999", "9999-1", "DAMAGED");
        assertThat(others.get("result").asString()).isEqualTo("NOT_ALLOWED");
        assertThat(others.get("explanation")).isEqualTo(missing.get("explanation"));
        assertThat(refunds.all()).isEmpty();
    }

    @Test
    void theNameAndTheNumberMustBeTheSameItem() throws Exception {
        JsonNode answer = refund(aisha, "REQUEST", "1001", "1001-2", "Wireless headphones", "DAMAGED");
        assertThat(answer.get("result").asString()).isEqualTo("NOT_ALLOWED");
        assertThat(answer.get("explanation").asString()).contains("1001-2 is Phone case");
        assertThat(refunds.all()).isEmpty();
    }

    @Test
    void checkingARefundChangesNothing() throws Exception {
        JsonNode answer = refund(aisha, "CHECK_ONLY", "1001", "1001-1", "DAMAGED");
        assertThat(answer.get("result").asString()).isEqualTo("ALLOWED");
        assertThat(answer.get("amount").decimalValue()).isEqualByComparingTo("91.50");
        assertThat(refunds.all()).isEmpty();
    }

    @Test
    void aRefundWaitsForAPersonAndIsPaidOnce() throws Exception {
        long id = refund(aisha, "REQUEST", "1001", "1001-1", "DAMAGED").get("refundId").asLong();
        assertThat(payments()).isZero();

        mvc.perform(decision(aisha, id, true)).andExpect(status().isForbidden());
        assertThat(payments()).isZero();

        mvc.perform(decision(lead, id, true)).andExpect(status().isOk());
        assertThat(payments()).isEqualTo(1);

        mvc.perform(decision(lead, id, true)).andExpect(status().isConflict());
        mvc.perform(decision(lead, id, false)).andExpect(status().isConflict());
        assertThat(payments()).isEqualTo(1);
    }

    @Test
    void askingTwiceGivesTheSameRefund() throws Exception {
        long first = refund(aisha, "REQUEST", "1001", "1001-1", "DAMAGED").get("refundId").asLong();
        long second = refund(aisha, "REQUEST", "1001", "1001-1", "CHANGED_MIND").get("refundId").asLong();
        assertThat(second).isEqualTo(first);
        assertThat(refunds.all()).hasSize(1);
    }

    @Test
    void aRejectedRefundCannotBeAskedForAgain() throws Exception {
        long id = refund(aisha, "REQUEST", "1001", "1001-1", "DAMAGED").get("refundId").asLong();
        mvc.perform(decision(lead, id, false)).andExpect(status().isOk());
        assertThat(refund(aisha, "REQUEST", "1001", "1001-1", "DAMAGED").get("result").asString())
                .isEqualTo("REJECTED");
        assertThat(payments()).isZero();
    }

    @Test
    void requestsAndDecisionsAtTheSameMomentStillGiveOnePayment() throws Exception {
        List<Optional<Long>> asked = together(() -> Optional.of(refunds
                .request("aisha", "1001", "1001-1", "Wireless headphones", Reason.DAMAGED, "It is broken").refund().id()));
        assertThat(asked).hasSize(8).containsOnly(asked.get(0));

        long id = asked.get(0).orElseThrow();
        List<Optional<Long>> decided =
                together(() -> refunds.decide(id, true, "lead").map(RefundService.Refund::id));
        assertThat(decided.stream().filter(Optional::isPresent)).hasSize(1);
        assertThat(payments()).isEqualTo(1);
    }

    @Test
    void customersSeeOnlyTheirOwnRefunds() throws Exception {
        refund(aisha, "REQUEST", "1001", "1001-1", "DAMAGED");
        assertThat(read(aisha, "/api/refunds")).hasSize(1);
        assertThat(read(lead, "/api/refunds")).hasSize(1);
        assertThat(read(ben, "/api/refunds")).isEmpty();
        mvc.perform(get("/api/activity").header("Authorization", "Bearer " + aisha))
                .andExpect(status().isForbidden());
    }

    @Test
    void aWrongPasswordIsRejected() throws Exception {
        mvc.perform(post("/api/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\": \"lead\", \"password\": \"wrong\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void theChatSaysSoWhenTheAgentIsDown() throws Exception {
        mvc.perform(post("/api/chat").header("Authorization", "Bearer " + aisha)
                .contentType(MediaType.APPLICATION_JSON).content("{\"message\": \"Hello\"}"))
                .andExpect(status().isServiceUnavailable());
    }

    private <T> List<T> together(Callable<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<T> results = new java.util.ArrayList<>();
            for (Future<T> result : pool.invokeAll(java.util.Collections.nCopies(8, task))) {
                results.add(result.get());
            }
            return results;
        } finally {
            pool.shutdown();
        }
    }

    private int payments() {
        return db.sql("SELECT COUNT(*) FROM payments").query(Integer.class).single();
    }

    private String login(String user) throws Exception {
        String body = mvc.perform(post("/api/login").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("username", user, "password", "a-test-password"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(body).get("token").asString();
    }

    private JsonNode read(String token, String path) throws Exception {
        return json.readTree(mvc.perform(get(path).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private MockHttpServletRequestBuilder decision(String token, long id, boolean approve) {
        return post("/api/refunds/" + id + "/decision").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content("{\"approve\": " + approve + "}");
    }

    private List<String> ids(String token) throws Exception {
        return tool(token, "list_orders", Map.of()).get("orders").valueStream()
                .map(order -> order.get("orderId").asString()).toList();
    }

    private JsonNode refund(String token, String action, String order, String item, String reason)
            throws Exception {
        return refund(token, action, order, item, "Wireless headphones", reason);
    }

    private JsonNode refund(
            String token, String action, String order, String item, String itemName, String reason)
            throws Exception {
        return tool(token, "refund_item", Map.of(
                "whatHappened", "It is broken", "orderId", order, "itemId", item, "itemName", itemName,
                "reason", reason, "action", action, "customerMessage", "It is broken"));
    }

    private JsonNode tool(String token, String name, Map<String, Object> arguments) throws Exception {
        JsonNode result = mcp(token, "tools/call", Map.of("name", name, "arguments", arguments)).get("result");
        assertThat(result.path("isError").asBoolean(false)).as(result.toString()).isFalse();
        return json.readTree(result.get("content").get(0).get("text").asString());
    }

    private JsonNode mcp(String token, String method, Map<String, Object> params) throws Exception {
        MvcResult result = mvc.perform(mcpRequest(token, method, params)).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        return json.readTree(result.getResponse().getContentAsString());
    }

    private int mcpStatus(String token) throws Exception {
        return mvc.perform(mcpRequest(token, "tools/list", Map.of())).andReturn().getResponse().getStatus();
    }

    private MockHttpServletRequestBuilder mcpRequest(String token, String method, Map<String, Object> params) {
        MockHttpServletRequestBuilder request = post("/mcp")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .content(json.writeValueAsString(
                        Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", params)));
        return token == null ? request : request.header("Authorization", "Bearer " + token);
    }
}
