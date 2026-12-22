package dev.ordersupport.orders;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

/** Passes chat messages to the Python agent, with the customer's own token. */
@RestController
class ChatController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);

    private final RestClient agent;

    ChatController(RestClient.Builder builder, OrdersProperties properties) {
        // HTTP/1.1, because the Python server doesn't support the HTTP/2 upgrade Java tries first.
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build());
        // A local model on a laptop can need more than a minute for several steps.
        factory.setReadTimeout(Duration.ofMinutes(5));
        this.agent = builder.baseUrl(properties.agentUrl()).requestFactory(factory).build();
    }

    record Message(UUID conversation, @NotBlank @Size(max = 1000) String message) {}

    record Line(String from, String text) {}

    record Conversation(UUID conversation, boolean waiting, List<Line> lines) {}

    @PostMapping("/api/chat")
    Conversation send(@Valid @RequestBody Message message, @AuthenticationPrincipal Jwt token) {
        return call(agent.post().uri("/chat").body(message), token);
    }

    @GetMapping("/api/chat/{id}")
    Conversation read(@PathVariable UUID id, @AuthenticationPrincipal Jwt token) {
        return call(agent.get().uri("/chat/{id}", id), token);
    }

    private static Conversation call(RestClient.RequestHeadersSpec<?> request, Jwt token) {
        try {
            return request.headers(h -> h.setBearerAuth(token.getTokenValue()))
                    .retrieve()
                    .body(Conversation.class);
        } catch (HttpClientErrorException.NotFound | HttpClientErrorException.Conflict e) {
            throw new ResponseStatusException(e.getStatusCode());
        } catch (RestClientException e) {
            log.error("Agent call failed: {}", e.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
    }
}
