package com.example.quant.agent.platform;

import static com.example.quant.agent.platform.SingleSymbolBenchmarkFixture.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingMode;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Both terminal labels point exclusively at in-memory fixtures. No HTTP transports, credentials,
 * application context or boot configuration. Deliberately collide owner, agent, symbol and exchange order ID.
 */
class PairedEngineIsolationTest {
    static class Terminal extends Scenario {
        final CountDownLatch blocked = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        boolean stall;

        Terminal(TradingMode mode) throws Exception {
            super(1,"SINGLE",0,0,true,mode,benchmarkJournal(mode),new DriverManagerDataSource(
                    "jdbc:h2:mem:paired_"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa",""));
        }

        @Override JsonNode get(String path) {
            if (stall && path.contains("/account/balance") && !registration) {
                blocked.countDown();
                try { assertThat(release.await(8,TimeUnit.SECONDS)).isTrue(); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
            }
            return super.get(path);
        }

        String assertEntryAndStop() {
            var account = all.get(1L);
            assertThat(account.checked).isOne();
            assertThat(account.posts).isOne();
            assertThat(account.trade.getExchangeMode()).isEqualTo(settings.mode().name());
            assertThat(account.protectedCount).isEqualTo(5);
            String id = account.entry.path("clOrdId").asText();
            assertThat(id).isNotBlank();
            assertThat(journal.venue()).isEqualTo(settings.mode().name());
            var history = AuthUserContext.callAs(owner(1), () -> journal.timeline(id,100));
            assertThat(history).filteredOn(e -> "AUTHORIZED".equals(e.stage())).singleElement().satisfies(e ->
                    assertThat(e.facts().at("/submittedOrder/clOrdId").asText()).isEqualTo(id));
            assertThat(AuthUserContext.callAs(owner(2), () -> journal.timeline(id,100))).isEmpty();
            return id;
        }

        @Override public void close() {
            super.close();
            ReflectionTestUtils.invokeMethod(journal,"shutdown");
        }
    }

    @ParameterizedTest
    @EnumSource(value=TradingMode.class,names={"DEMO","LIVE"})
    void otherTerminalStillSubmitsAndProtectsWhilePeerIsBlockedAtTheSameAccount(TradingMode delayed) throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        var other = delayed == TradingMode.LIVE ? TradingMode.DEMO : TradingMode.LIVE;
        try (var slow = new Terminal(delayed); var fast = new Terminal(other)) {
            slow.prepare();
            fast.prepare();
            slow.stall = true;
            var completing = pool.submit(() -> slow.execute(0));
            String fastId;
            try {
                assertThat(slow.blocked.await(4,TimeUnit.SECONDS)).isTrue();
                fast.execute(0);
                fast.reconcile();
                fastId = fast.assertEntryAndStop();
                assertThat(slow.all.get(1L).posts).isZero();
                assertThat(completing).isNotDone();
            } finally { slow.release.countDown(); }
            completing.get(5,TimeUnit.SECONDS);
            slow.reconcile();
            String slowId = slow.assertEntryAndStop();
            assertThat(slowId).isNotEqualTo(fastId);
            AuthUserContext.runAs(owner(1),() -> {
                assertThat(fast.journal.timeline(slowId,100)).isEmpty();
                assertThat(slow.journal.timeline(fastId,100)).isEmpty();
            });
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(5,TimeUnit.SECONDS)).isTrue();
        }
    }
}
