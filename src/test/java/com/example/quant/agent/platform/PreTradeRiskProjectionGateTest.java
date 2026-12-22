package com.example.quant.agent.platform;

import com.example.quant.account.AccountSnapshotService;
import com.example.quant.account.PositionSnapshotService;
import com.example.quant.account.dto.PositionSummary;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.AccountRiskProperties;
import com.example.quant.config.AgentProperties;
import com.example.quant.config.ContractProperties;
import com.example.quant.config.SingleSymbolProperties;
import com.example.quant.ledger.AccountBillLedgerService;
import com.example.quant.ledger.LedgerPnlService;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.order.PendingOrderRepository;
import com.example.quant.realtime.live.PrivateAccountSnapshots;
import com.example.quant.risk.AccountRiskGuardService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static com.example.quant.config.TradingMode.DEMO;
import static java.math.BigDecimal.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PreTradeRiskProjectionGateTest {
    private static final String BTC = "BTC-USDT-SWAP";
    private static final String ETH = "ETH-USDT-SWAP";
    private static final String OWNER = "fixture";
    private final ExecutionPulse pulse = new ExecutionPulse();
    private final PrivateAccountSnapshots streams = new PrivateAccountSnapshots(pulse);
    private final Clock clock = mock(Clock.class);
    private final PreTradeRiskSnapshots projections = new PreTradeRiskSnapshots(pulse,streams,DEMO,clock);
    private final AccountSnapshotService accounts = mock(AccountSnapshotService.class);
    private final PositionSnapshotService positions = mock(PositionSnapshotService.class);
    private final LedgerPnlService ledger = mock(LedgerPnlService.class);
    private final AccountDayRisk daily = mock(AccountDayRisk.class);
    private final AccountBillLedgerService bills = mock(AccountBillLedgerService.class);
    private final AccountRiskProperties caps = new AccountRiskProperties();
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String,Object> payload = Map.of("clOrdId","fixture1","instId",BTC,"side","buy",
            "tdMode","isolated","ordType","market","sz","1","attachAlgoOrds",
            List.of(Map.of("slTriggerPx","79200","slTriggerPxType","mark","slOrdPx","-1")));
    private PrivateAccountSnapshots.Feed feed;
    private PreTradeRiskEngine risk;
    private Instant now;

    private static AccountSnapshotService.VerifiedFunds funds(long equity) {
        return new AccountSnapshotService.VerifiedFunds(valueOf(equity), valueOf(1000), valueOf(1000));
    }

    @BeforeEach void setup() throws Exception {
        var limits = new ContractProperties(true,"OKX",30,"SWAP","USDT",null,null,null,null,
                10,"isolated",null,new BigDecimal(".01"),new BigDecimal(".03"),null,false);
        var properties = new SingleSymbolProperties();
        properties.setEnabled(true);
        caps.setAccountMaxGrossExposureUsdt(valueOf(2000));
        when(accounts.verifiedFunds()).thenReturn(funds(1000));
        var leg = new PositionSummary(ETH,"long","2.0",valueOf(4000),valueOf(-2),null,null,
                "isolated",TEN,null,valueOf(80),null,"DEMO");
        when(positions.verifiedRiskPositions()).thenReturn(List.of(leg));
        when(ledger.summary(OWNER)).thenReturn(new LedgerPnlService.Summary(null,null,new BigDecimal("1.5"),
                null,ZERO,"EXCHANGE_RECENT_LEDGER"));
        var rest = new AccountDayRisk.Remainder(ETH,"buy",valueOf(2),valueOf(3),valueOf(4000));
        when(daily.read(eq(OWNER),eq("DEMO"),any(),isNull())).thenReturn(
                new AccountDayRisk.Snapshot(valueOf(-3),Map.of(ETH,valueOf(7)),List.of(rest)));
        var agents = mock(TradingAgentRepository.class);
        var agent = new TradingAgentEntity();
        agent.setId(1L);
        agent.setUserName(OWNER);
        agent.setActiveSymbol(BTC);
        agent.setMode(TradingAgentMode.SINGLE_SYMBOL);
        agent.setRunMode(TradingAgentRunMode.AUTO);
        agent.setStatus(TradingAgentStatus.RUNNING);
        agent.setAllocatedBudgetUsdt(valueOf(1000));
        var policy = new ExitPolicyResolver().resolve(agent,BTC);
        when(agents.findByUserNameOrderByUpdatedAtDesc(OWNER)).thenReturn(List.of(agent));
        risk = new PreTradeRiskEngine(new AccountRiskGuardService(caps,null,null),accounts,positions,ledger,
                daily,mock(PendingOrderRepository.class),agents,mock(SingleSymbolTradeRecordRepository.class),
                symbol -> new OkxInstrumentRules(symbol,new BigDecimal(".01"),symbol.substring(0,3),
                        ONE,ONE,new BigDecimal(".1")),properties,limits,new AgentProperties(),json);
        ReflectionTestUtils.setField(risk,"bills",bills);
        risk.configureObservations(projections);
        pulse.subscribe(projections::onPulse);
        now = Instant.now();
        when(clock.instant()).thenReturn(now);
        feed = streams.begin(OWNER,DEMO,clock);
        var intent = new SingleSymbolLiveEntry.Intent("fixture1",BTC,"long",10,ONE,
                valueOf(80000),valueOf(82000),valueOf(79200),"fixture","fixture",null,
                policy.toJson(),"DEMO",now.toEpochMilli(),now.toEpochMilli(),null);
        agent.setPendingEntryJson(json.writeValueAsString(intent));
    }

    private void stream(String quantity) {
        var rows = json.createArrayNode();
        rows.addObject().put("instId",ETH).put("posSide","long").put("pos",quantity)
                .put("mgnMode","isolated").put("uTime",now.toEpochMilli());
        feed.receive("positions",rows,now);
        rows = json.createArrayNode();
        rows.addObject().put("instId",ETH).put("posSide","long").put("side","buy").put("ordId","mock")
                .put("state","partially_filled").put("sz","5").put("accFillSz","2").put("uTime",now.toEpochMilli());
        feed.receive("orders",rows,now);
        rows = json.createArrayNode();
        rows.addObject().put("uTime",now.toEpochMilli()).putArray("details").addObject()
                .put("ccy","USDT").put("availBal","0").put("eq","3");
        feed.receive("account",rows,now);
        feed.reconciled(feed.version(),true);
        projections.drain();
    }

    private PreTradeRiskEngine.Approval approve() {
        return AuthUserContext.callAs(OWNER, () -> risk.verify(payload,DEMO));
    }

    private PreTradeRiskSnapshots.View view() {
        return AuthUserContext.callAs(OWNER, () -> projections.snapshot(OWNER,DEMO,BTC));
    }

    @Test void privateFactsAreReconciledButCannotReplaceAnyLiveCheckOrTheFinalCallback() {
        stream("2");
        var approved = approve();
        projections.drain();
        var v = view();
        assertThat(v.account().usdtAvailable()).isZero();
        assertThat(v.verified().totalEquity()).isEqualByComparingTo("1000");
        assertThat(v.verified().workingNotional()).isEqualByComparingTo("120");
        assertThat(v.verified().projectedGross()).isEqualByComparingTo("1000");
        assertThat(v.verified().committed()).isEqualByComparingTo("10");
        assertThat(v.verified().reserved()).isEqualByComparingTo("7");
        assertThat(v.verified().remainingBeforeEntry()).isEqualByComparingTo("20");
        assertThat(v.verified().remainingAfterEntry()).isEqualByComparingTo(
                valueOf(20).subtract((BigDecimal) approved.facts().get("estimatedLoss")));
        assertThat(v.verified().feeSlipStatus()).isEqualTo("FROZEN_POLICY");
        assertThat(v.verified().recentLedgerFunding()).isEqualByComparingTo("1.5");
        assertThat(v.verified().rules().instId()).isEqualTo(BTC);
        assertThat(v.verified().positionsCheck()).isEqualTo("MATCHED_OBSERVATIONS");
        assertThat(v.verified().ordersCheck()).isEqualTo("MATCHED_OBSERVATIONS");
        assertThat(approved.facts()).doesNotContainKeys("usdtAvailable","usdtEquity","projection");
        when(accounts.verifiedFunds()).thenReturn(funds(100));
        assertThatThrownBy(this::approve).hasMessage("ENTRY_SINGLE_LOSS_LIMIT");
        assertThat(view().verified()).isNull();
        verify(accounts,times(2)).verifiedFunds();
        verify(accounts,never()).verifiedEquity();
        verify(positions,times(2)).verifiedRiskPositions();
        verify(bills,times(2)).refreshFunding(eq(OWNER),eq("DEMO"),any());
        verify(ledger,times(2)).summary(OWNER);
        verify(daily,times(2)).read(eq(OWNER),eq("DEMO"),any(),isNull());
        doThrow(new IllegalStateException("ACCOUNT_FILLS_UNVERIFIED")).when(daily).requireVerifiedFills(OWNER,"DEMO");
        assertThatThrownBy(() -> AuthUserContext.runAs(OWNER,approved.recheck()))
                .hasMessage("ACCOUNT_FILLS_UNVERIFIED");
    }

    @Test void missingDifferentAndStalePrivateFactsLeaveOutcomesAndGrossCapUnchanged() {
        var baseline = approve().facts();
        stream("9");
        assertThat(approve().facts()).isEqualTo(baseline);
        projections.drain();
        assertThat(view().verified().positionsCheck()).isEqualTo("DIFFERENT");
        when(clock.instant()).thenReturn(now.plusSeconds(6));
        assertThat(view().verificationStatus()).isEqualTo("STALE");
        assertThat(view().verified()).isNull();
        when(clock.instant()).thenReturn(now.plusSeconds(31));
        assertThat(view().status()).isEqualTo("STALE");
        assertThat(approve().facts()).isEqualTo(baseline);
        caps.setAccountMaxGrossExposureUsdt(new BigDecimal("999.99"));
        assertThatThrownBy(this::approve).hasMessage("ACCOUNT_GROSS_EXPOSURE_EXCEEDED");
    }

    @Test void anAccountChangeDuringVerificationOrBeforeBackgroundCompletionCannotResurrectThePreviousRound() {
        stream("2");
        approve();
        stream("3");
        assertThat(view().verified()).isNull();
        when(accounts.verifiedFunds()).thenAnswer(ignored -> {
            stream("4");
            return funds(1000);
        });
        approve();
        projections.drain();
        assertThat(view().verified()).isNull();
        assertThat(view().account().held().get(new AccountDayRisk.Position(ETH,"buy"))).isEqualByComparingTo("4");
    }

    @Test void staleOrReconnectedObservationsCannotBeCountedAsReconciledEvenWithoutAPulse() {
        var counters = new java.util.ArrayList<String>();
        pulse.observe(new ExecutionPulse.Observer() {
            @Override public void count(String code) { counters.add(code); }
        });
        stream("2");
        approve();
        feed = streams.begin(OWNER, DEMO, clock); // reconnect alone emits no account-version pulse
        projections.drain();
        assertThat(view().verified()).isNull();
        assertThat(counters).doesNotContain("risk_projection_checked");
        stream("2");
        approve();
        when(clock.instant()).thenReturn(now.plusSeconds(31));
        projections.drain();
        assertThat(counters).doesNotContain("risk_projection_checked");
    }

    @Test void independentProjectionFailureCannotMakeAValidOrAnInvalidOrderChangeItsOutcome() {
        var original = approve().facts();
        stream("2");
        // Only the diagnostic projection uses this injected clock. The final checks use real time.
        when(clock.instant()).thenThrow(new IllegalStateException("PROJECTION_DISABLED"));
        assertThat(approve().facts()).isEqualTo(original);
        when(ledger.summary(OWNER)).thenReturn(null);
        assertThatThrownBy(this::approve).hasMessage("DAILY_LEDGER_SYNC_REQUIRED");
    }
}
