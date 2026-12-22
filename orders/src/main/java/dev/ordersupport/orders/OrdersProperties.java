package dev.ordersupport.orders;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.core.io.Resource;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("orders")
public record OrdersProperties(
        @NotBlank @Size(min = 32) String jwtSecret,
        @NotBlank @Size(min = 12) String demoPassword,
        @NotBlank String agentUrl,
        @NotNull Resource seed) {

    /** Keeps the secrets out of logs. */
    @Override
    public String toString() {
        return "OrdersProperties[agentUrl=" + agentUrl + "]";
    }
}
