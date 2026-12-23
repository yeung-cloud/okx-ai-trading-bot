package com.example.quant.agent.platform;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;

@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class TradingAgentRevisionTest {
    @Autowired TradingAgentRepository agents;
    @Autowired PlatformTransactionManager transactions;

    @Test void screeningCanOnlyUpdateTheDisplayOfTheSameIdleRevision() {
        var row = new TradingAgentEntity();
        row.setUserName("market-preview");
        row.setName("market-preview");
        row.setActiveSymbol("ETH-USDT-SWAP");
        var last = Instant.parse("2026-06-24T00:00:00Z");
        row.setCreatedAt(last);
        row.setUpdatedAt(last);
        row.setLastRunAt(last);
        row.setNextTradeAt(last.plusSeconds(60));
        row.setRunMode(TradingAgentRunMode.AUTO);
        row.setMode(TradingAgentMode.SINGLE_SYMBOL);
        row.setStatus(TradingAgentStatus.RUNNING);
        var id = agents.saveAndFlush(row).getId();
        var before = agents.findById(id).orElseThrow();
        long revision = before.getRevision();
        try {
            String owner = row.getUserName();
            String symbol = row.getActiveSymbol();
            assertThat(agents.displayMarketScreen(id, "other", symbol, revision, "SKIP_NO_SETUP", "wrong")).isZero();
            assertThat(agents.displayMarketScreen(id, owner, "BTC-USDT-SWAP", revision, "SKIP_NO_SETUP", "wrong")).isZero();
            assertThat(agents.displayMarketScreen(id, owner, symbol, revision, "SKIP_OVEREXTENDED", "preview")).isOne();
            var screen = agents.findById(id).orElseThrow();
            assertThat(screen.getLastDecision()).isEqualTo("SKIP_OVEREXTENDED");
            assertThat(screen.getLastSummary()).isEqualTo("preview");
            assertThat(screen.getRevision()).isEqualTo(revision);
            assertThat(screen.getLastRunAt()).isEqualTo(last);
            assertThat(screen.getUpdatedAt()).isEqualTo(last);
            assertThat(screen.getNextTradeAt()).isEqualTo(last.plusSeconds(60));
            assertThat(agents.fixedApprovalRevision(id, owner, symbol)).contains(revision);
            screen.setPendingEntryJson("{\"id\":\"recorded\"}");
            var pending = agents.saveAndFlush(screen);
            assertThat(pending.getRevision()).isGreaterThan(revision);
            assertThat(agents.displayMarketScreen(id, owner, symbol, pending.getRevision(), "SKIP_NO_SETUP", "held")).isZero();
            pending.setPendingEntryJson(null);
            var flat = agents.saveAndFlush(pending);
            assertThat(agents.displayMarketScreen(id, owner, symbol, revision, "SKIP_NO_SETUP", "stale")).isZero();
            flat.setStatus(TradingAgentStatus.PAUSED);
            var paused = agents.saveAndFlush(flat);
            assertThat(agents.displayMarketScreen(id, owner, symbol, paused.getRevision(), "SKIP_NO_SETUP", "paused")).isZero();
            assertThat(agents.findById(id).orElseThrow().getLastSummary()).isEqualTo("preview");
        } finally {
            agents.deleteById(id);
        }
    }

    @Test void queuedDispatchChecksCommittedOwnerModeStatusAndRevisionAgain() {
        var row = new TradingAgentEntity();
        row.setName("guard-probe");
        row.setUserName("guard-probe");
        row.setCreatedAt(Instant.now());
        row.setUpdatedAt(row.getCreatedAt());
        row.setStatus(TradingAgentStatus.RUNNING);
        row.setRunMode(TradingAgentRunMode.AUTO);
        row = agents.saveAndFlush(row);
        var id = row.getId();
        var approval = AgentEntryGuard.capture(row, false);
        try {
            assertThat(agents.executionRevision(id, "guard-probe", TradingAgentStatus.RUNNING)).contains(row.getRevision());
            assertThat(agents.executionRevision(id, "other-owner", TradingAgentStatus.RUNNING)).isEmpty();
            assertThatThrownBy(() -> approval.execute(agents, () -> {
                var updated = agents.findById(id).orElseThrow();
                updated.setStatus(TradingAgentStatus.PAUSED);
                agents.saveAndFlush(updated);
                AgentEntryGuard.requireUnchanged(agents);
                return true;
            })).hasMessage("AGENT_AUTHORIZATION_CHANGED");
            var resumed = agents.findById(id).orElseThrow();
            resumed.setStatus(TradingAgentStatus.RUNNING);
            agents.saveAndFlush(resumed);
            assertThatThrownBy(() -> approval.execute(agents, () -> true)).hasMessage("AGENT_AUTHORIZATION_CHANGED");
            assertThat(AgentEntryGuard.capture(agents.findById(id).orElseThrow(), false)
                    .execute(agents, () -> true)).isTrue();
        } finally { agents.deleteById(id); }
    }

    @Test void oldPauseSnapshotCannotEraseCommittedExchangeIntent() {
        TradingAgentEntity created = new TradingAgentEntity();
        created.setUserName("revision-test");
        created.setName("revision-test");
        created.setCreatedAt(Instant.now());
        created.setUpdatedAt(created.getCreatedAt());
        created.setStatus(TradingAgentStatus.RUNNING);
        Long id = agents.saveAndFlush(created).getId();
        try {
            TradingAgentEntity userSnapshot = agents.findById(id).orElseThrow();
            TradingAgentEntity execution = agents.findById(id).orElseThrow();
            execution.setPendingEntryJson("{\"id\":\"original-entry\"}");
            execution.setRevision(agents.flushRevision(execution));
            userSnapshot.setStatus(TradingAgentStatus.PAUSED);
            assertThatThrownBy(() -> agents.saveAndFlush(userSnapshot))
                    .isInstanceOf(OptimisticLockingFailureException.class);

            TradingAgentEntity committed = agents.findById(id).orElseThrow();
            assertThat(committed.getPendingEntryJson()).isEqualTo(execution.getPendingEntryJson());
            assertThat(committed.getStatus()).isEqualTo(TradingAgentStatus.RUNNING);
            assertThat(committed.getVersionNo()).isEqualTo(created.getVersionNo());

            // A failed ledger write must roll back both the cleared intent and its revision.
            long intentRevision = execution.getRevision();
            execution.setPendingEntryJson(null);
            execution.setActiveOrderId("confirmed-order");
            var tx = new TransactionTemplate(transactions);
            assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
                assertThat(agents.flushRevision(execution)).isGreaterThan(intentRevision);
                throw new IllegalStateException("ledger rollback");
            })).hasMessage("ledger rollback");
            assertThat(agents.findById(id).orElseThrow().getPendingEntryJson()).isEqualTo(committed.getPendingEntryJson());
            assertThat(execution.getRevision()).isEqualTo(intentRevision);

            execution.setRevision(agents.flushRevision(execution));
            execution.setLastDecision("SETTLED");
            execution.setRevision(agents.flushRevision(execution));
            TradingAgentEntity latest = agents.findById(id).orElseThrow();
            assertThat(latest.getRevision()).isEqualTo(execution.getRevision());
            assertThat(latest.getActiveOrderId()).isEqualTo("confirmed-order");
            assertThat(latest.getPendingEntryJson()).isNull();
        } finally {
            agents.deleteById(id);
        }
    }

    @Test void fixedEntryMustStillBelongToTheSameRunningAutomaticAgentAndRevision() {
        var row = new TradingAgentEntity();
        row.setUserName("fixed-execution");
        row.setName("fixed-execution");
        row.setActiveSymbol("ETH-USDT-SWAP");
        row.setCreatedAt(Instant.now());
        row.setUpdatedAt(row.getCreatedAt());
        row.setRunMode(TradingAgentRunMode.AUTO);
        row.setMode(TradingAgentMode.SINGLE_SYMBOL);
        row.setStatus(TradingAgentStatus.RUNNING);
        var id = agents.saveAndFlush(row).getId();
        try {
            assertThat(agents.fixedExecutionRevision(id, row.getUserName())).isEmpty();
            var before = agents.fixedApprovalRevision(id,row.getUserName(),row.getActiveSymbol()).orElseThrow();
            assertThat(agents.fixedApprovalRevision(id,"different",row.getActiveSymbol())).isEmpty();
            assertThat(agents.fixedApprovalRevision(id,row.getUserName(),"BTC-USDT-SWAP")).isEmpty();
            row.setMaxLeverage(5);
            row.setRevision(agents.flushRevision(row));
            assertThat(agents.fixedApprovalRevision(id,row.getUserName(),row.getActiveSymbol()).orElseThrow()).isGreaterThan(before);
            row.setStatus(TradingAgentStatus.PAUSED);
            row.setRevision(agents.flushRevision(row));
            assertThat(agents.fixedApprovalRevision(id,row.getUserName(),row.getActiveSymbol())).isEmpty();
            row.setStatus(TradingAgentStatus.RUNNING);
            row.setPendingEntryJson("{}");
            var approved = agents.flushRevision(row);
            assertThat(agents.fixedApprovalRevision(id,row.getUserName(),row.getActiveSymbol())).isEmpty();
            assertThat(agents.fixedExecutionRevision(id, row.getUserName())).contains(approved);
            assertThat(agents.fixedExecutionRevision(id, "another-owner")).isEmpty();
            var changed = agents.findById(id).orElseThrow();
            changed.setStatus(TradingAgentStatus.PAUSED);
            changed.setRevision(agents.flushRevision(changed));
            assertThat(agents.fixedExecutionRevision(id, row.getUserName())).isEmpty();
            changed.setStatus(TradingAgentStatus.RUNNING);
            changed.setRevision(agents.flushRevision(changed));
            assertThat(agents.fixedExecutionRevision(id, row.getUserName())).contains(changed.getRevision());
            assertThat(changed.getRevision()).isGreaterThan(approved);
            changed.setExitOnly(true);
            changed.setRevision(agents.flushRevision(changed));
            assertThat(agents.fixedExecutionRevision(id, row.getUserName())).isEmpty();
            changed.setExitOnly(false);
            changed.setActivePositionSide("");
            changed.setRevision(agents.flushRevision(changed));
            assertThat(agents.fixedExecutionRevision(id, row.getUserName())).contains(changed.getRevision());
            changed.setActivePositionSide("long");
            changed.setRevision(agents.flushRevision(changed));
            assertThat(agents.fixedExecutionRevision(id, row.getUserName())).isEmpty();
            changed.setActivePositionSide(null);
            changed.setRunMode(TradingAgentRunMode.PAPER);
            changed.setRevision(agents.flushRevision(changed));
            assertThat(agents.fixedExecutionRevision(id, row.getUserName())).isEmpty();
            changed.setRunMode(TradingAgentRunMode.AUTO);
            changed.setMode(TradingAgentMode.MULTI_SYMBOL);
            changed.setRevision(agents.flushRevision(changed));
            assertThat(agents.fixedExecutionRevision(id, row.getUserName())).isEmpty();
        } finally {
            agents.deleteById(id);
        }
    }
}
