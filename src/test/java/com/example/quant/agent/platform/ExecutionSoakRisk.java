package com.example.quant.agent.platform;

import com.example.quant.agent.budget.AutoTradeBudgetService;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.AgentProperties;
import com.example.quant.ledger.LedgerPnlService;
import com.example.quant.risk.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.test.util.ReflectionTestUtils;
import static com.example.quant.agent.platform.ExecutionSoakScenario.*;
import static org.mockito.Mockito.*;

/** Independent ordinary-entry reservation canary. Repository doubles hold only the fixture's own state. */
final class ExecutionSoakRisk {
    private static final String OWNER = "soak-risk";
    private final AgentProperties config = new AgentProperties();
    final LedgerPnlService ledger = stub(LedgerPnlService.class);
    private final AutoTradeBudgetService budget = new AutoTradeBudgetService(config);
    private final Map<String,DailyRiskEntryClaimEntity> held = new HashMap<>();
    private final DailyRiskService risk;
    private DailyRiskStateEntity state;

    ExecutionSoakRisk() {
        when(ledger.summary(anyString())).thenReturn(new LedgerPnlService.Summary(null,null,null,null,
                BigDecimal.ZERO,"EXCHANGE_RECENT_LEDGER"));
        var states = stub(DailyRiskStateRepository.class);
        var claims = stub(DailyRiskEntryClaimRepository.class);
        when(states.findForUpdate(eq(OWNER),any(),eq("DEMO"))).thenAnswer(i ->
                Optional.ofNullable(state).filter(s -> s.getTradeDay().equals(i.getArgument(1))));
        when(states.save(any())).thenAnswer(i -> state = i.getArgument(0));
        when(claims.findByUserNameAndTradeDayAndEntryKeyAndExchangeMode(eq(OWNER),any(),anyString(),eq("DEMO")))
                .thenAnswer(i -> Optional.ofNullable(held.get(i.getArgument(2))));
        when(claims.findFirstByUserNameAndEntryKeyAndExchangeMode(eq(OWNER),anyString(),eq("DEMO")))
                .thenAnswer(i -> Optional.ofNullable(held.get(i.getArgument(1))));
        when(claims.save(any())).thenAnswer(i -> {
            var claim = i.<DailyRiskEntryClaimEntity>getArgument(0);
            held.put(claim.getEntryKey(),claim);
            return claim;
        });
        doAnswer(i -> {
            held.remove(i.<DailyRiskEntryClaimEntity>getArgument(0).getEntryKey());
            return null;
        }).when(claims).delete(any());
        risk = new DailyRiskService(config, states, claims, ledger);
        set(risk, "exchangeMode", "DEMO");
    }

    Map<String, Object> snapshot() {
        // Distinguish a leaked reservation from a released record still held by the service.
        var cached = (Map<?,?>) ReflectionTestUtils.getField(budget,"reservations");
        return AuthUserContext.callAs(OWNER, () -> Map.of("openClaims",held.size(),
                "entryCount",state.getEntryCount(),"reserved",budget.reservedBudget(),
                "used",budget.usedBudget(),"cachedReservations",cached.size()));
    }

    void round(ExecutionSoakMetrics metrics) {
        AuthUserContext.runAs(OWNER, () -> {
            var key = UUID.randomUUID();
            var reservation = budget.reserveBudget(UUID.randomUUID(), key, ETH, BigDecimal.TEN, PRICE);
            metrics.require(budget.isReserved(reservation.reservationId(),key), "budget_missing");
            var at = Instant.now();
            for (int attempt = 0; attempt < 2; attempt++) {
                metrics.require(risk.claimAutomaticEntry(OWNER,key.toString(),n("1000"),at,BigDecimal.ONE).allowed(),
                        "risk_claim_failed");
                metrics.require(held.size() == 1 && state.getEntryCount() == 1
                        && held.get(key.toString()).getReservedLossUsdt().compareTo(BigDecimal.ONE) == 0,
                        "repeated_claim");
            }
            risk.releaseDefinitiveFailure(OWNER,key.toString(),at);
            risk.releaseDefinitiveFailure(OWNER,key.toString(),at);
            budget.release(reservation.reservationId(),"SOAK_EXPLICIT_REJECTION");
            metrics.require(held.isEmpty() && state.getEntryCount() == 0 && budget.reservedBudget().signum() == 0
                    && budget.usedBudget().signum() == 0,"unreleased_budget");
            metrics.increment("ordinary_claim_release");
        });
    }
}
