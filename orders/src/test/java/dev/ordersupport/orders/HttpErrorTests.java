package dev.ordersupport.orders;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

/** Runs a real server, because error codes take a different path there than in MockMvc. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class HttpErrorTests {

    private static HttpServer agent;

    @LocalServerPort int port;
    @Autowired JsonMapper json;

    /** A stand-in agent that answers 404 for reading a chat and 409 for sending a message. */
    @DynamicPropertySource
    static void fakeAgent(DynamicPropertyRegistry registry) throws IOException {
        agent = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        agent.createContext("/chat", exchange -> {
            exchange.sendResponseHeaders(exchange.getRequestMethod().equals("GET") ? 404 : 409, -1);
            exchange.close();
        });
        agent.start();
        registry.add("orders.agent-url", () -> "http://127.0.0.1:" + agent.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        agent.stop(0);
    }

    @Test
    void errorsKeepTheirMeaning() throws Exception {
        String login = send("POST", "/api/login", null,
                "{\"username\": \"aisha\", \"password\": \"a-test-password\"}").body();
        String token = json.readTree(login).get("token").asString();

        assertThat(send("GET", "/api/chat/00000000-0000-0000-0000-000000000000", token, "").statusCode())
                .isEqualTo(404);
        assertThat(send("POST", "/api/chat", token, "{\"message\": \"Hello\"}").statusCode()).isEqualTo(409);
        assertThat(send("GET", "/api/refunds", null, "").statusCode()).isEqualTo(401);
    }

    private HttpResponse<String> send(String method, String path, String token, String body)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
