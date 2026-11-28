package com.example.cachedb.sample.dashboard;

import com.example.cachedb.sample.controls.ControlsAccess;
import com.reactor.cachedb.core.causal.CacheCausalContext;
import com.reactor.cachedb.core.readmodel.*;
import com.reactor.cachedb.core.tenant.CacheTenantContext;
import java.time.Instant;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/examples/v019/stock-dashboard")
@ConditionalOnProperty(prefix = "sample.stock-dashboard", name = "enabled", havingValue = "true")
public final class StockDashboardController {
    private static final System.Logger LOG = System.getLogger(StockDashboardController.class.getName());
    private final ControlsAccess access;
    private final StockDashboard dashboard;

    public StockDashboardController(ControlsAccess access, StockDashboard dashboard) {
        this.access = access;
        this.dashboard = dashboard;
    }

    /** A null snapshot means missing, never a real count of zero. */
    public record View(CountFacetRead.Status status, Instant checkedAt, CountFacetSnapshot snapshot) {
        static View of(CountFacetRead read) {
            return new View(read.status(), read.checkedAt(), read.snapshot().orElse(null));
        }
    }

    @GetMapping
    public View inspect(@RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "X-CacheDB-Causal", defaultValue = "") String causal) {
        return scoped(auth, causal, () -> View.of(dashboard.inspect()));
    }

    @GetMapping("/fresh")
    public View fresh(@RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "X-CacheDB-Causal", defaultValue = "") String causal) {
        return scoped(auth, causal, () -> {
            var read = dashboard.inspect();
            if (read.status() != CountFacetRead.Status.FRESH)
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Refresh the dashboard explicitly");
            return View.of(read);
        });
    }

    @PostMapping("/refresh")
    public ResponseEntity<CountFacetRefresh> refresh(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "X-CacheDB-Causal", defaultValue = "") String causal) {
        return scoped(auth, causal, () -> {
            var result = dashboard.refresh();
            return switch (result.status()) {
                case PUBLISHED -> ResponseEntity.ok(result);
                case BUSY -> ResponseEntity.status(HttpStatus.CONFLICT).header("Retry-After", "1").body(result);
                case LEASE_LOST -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(result);
            };
        });
    }

    private <T> T scoped(String auth, String causal, Supplier<T> action) {
        String tenant = access.tenant(auth);
        if (!causal.isEmpty() || CacheCausalContext.hasRequirements())
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Aggregate snapshots cannot satisfy a causal token");
        try (var scope = CacheTenantContext.withTenant(tenant)) {
            return action.get();
        }
    }

    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<ProblemDetail> failure(RuntimeException failure) {
        if (failure instanceof ResponseStatusException expected)
            return ResponseEntity.status(expected.getStatusCode())
                    .body(ProblemDetail.forStatusAndDetail(expected.getStatusCode(), expected.getReason()));
        LOG.log(System.Logger.Level.WARNING, "Stock dashboard failed: {0}", failure.getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(
                ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "Stock dashboard is unavailable"));
    }
}
