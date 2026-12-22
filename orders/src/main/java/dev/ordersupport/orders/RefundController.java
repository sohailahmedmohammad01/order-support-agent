package dev.ordersupport.orders;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class RefundController {

    private final RefundService refunds;
    private final ActivityLog log;

    RefundController(RefundService refunds, ActivityLog log) {
        this.refunds = refunds;
        this.log = log;
    }

    record Choice(@NotNull Boolean approve) {}

    /** A customer sees their own refunds. A support lead sees all of them. */
    @GetMapping("/api/refunds")
    List<RefundService.Refund> list(@AuthenticationPrincipal Jwt token) {
        return token.getClaimAsString("role").equals("lead")
                ? refunds.all()
                : refunds.of(token.getSubject());
    }

    /** Only a support lead gets here. See SecurityConfig. */
    @PostMapping("/api/refunds/{id}/decision")
    RefundService.Refund decide(
            @PathVariable long id, @Valid @RequestBody Choice choice, @AuthenticationPrincipal Jwt token) {
        return refunds.decide(id, choice.approve(), token.getSubject())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT));
    }

    @GetMapping("/api/activity")
    List<ActivityLog.Entry> activity() {
        return log.latest();
    }
}
