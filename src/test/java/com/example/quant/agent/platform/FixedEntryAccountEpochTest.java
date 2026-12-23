package com.example.quant.agent.platform;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingMode;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.realtime.event.MarketEvent;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.util.ReflectionTestUtils;
import static com.example.quant.agent.platform.SingleSymbolBenchmarkFixture.owner;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.when;

/** Isolated engine, in-memory H2 journal and a mock transport. There is no client credential or HTTP connection. */
class FixedEntryAccountEpochTest {
    enum Change {
        FIRST_BALANCE, WALLET, ALGO_PAGE, OPEN_ORDERS, DISCONNECT, PRICE,
        BEFORE_LEVERAGE, LEVERAGE_ACK, BEFORE_SEND, AFTER_SEND, OTHER_OWNER
    }

    private static final class Terminal extends PairedEngineIsolationTest.Terminal {
        final Change phase;
        final ExecutionPulse pulse;
        final AtomicBoolean injected = new AtomicBoolean();
        final AtomicInteger walletReads = new AtomicInteger();
        final AtomicInteger leverageWrites = new AtomicInteger();

        Terminal(Change phase) throws Exception {
            super(TradingMode.DEMO);
            this.phase = phase;
            // The benchmark does not ordinarily save a rejection and evaluate again.
            // Simulate the entity and new revision returned by the repository on commit.
            when(agents.save(any(TradingAgentEntity.class))).thenAnswer(invocation -> {
                TradingAgentEntity saved = invocation.getArgument(0);
                saved.setRevision(saved.getRevision() + 1);
                return saved;
            });
            pulse = (ExecutionPulse) ReflectionTestUtils.getField(engine, "pulse");
        }

        private void change() {
            if (!injected.compareAndSet(false, true)) return;
            if (phase == Change.DISCONNECT) pulse.invalidateAccount(owner(1));
            else pulse.account(owner(phase == Change.OTHER_OWNER ? 2 : 1), "BTC-USDT-SWAP", "ORDER", null, Instant.now());
        }

        @Override JsonNode get(String path) {
            var result = super.get(path);
            if (registration || protectionRound) return result;
            boolean apply = switch (phase) {
                case FIRST_BALANCE, WALLET -> path.contains("/account/balance")
                        && walletReads.incrementAndGet() == (phase == Change.FIRST_BALANCE ? 1 : 2);
                case ALGO_PAGE -> path.contains("/trade/orders-algo-pending") && path.contains("ordType=trigger");
                case OPEN_ORDERS, DISCONNECT, OTHER_OWNER -> path.contains("/trade/orders-pending");
                case PRICE -> path.contains("/market/books");
                default -> false;
            };
            if (apply) change();
            return result;
        }

        @Override JsonNode checkedPost(String path, Map<String,Object> payload, Runnable check) {
            if (phase == Change.BEFORE_LEVERAGE && path.endsWith("/account/set-leverage")
                    || phase == Change.BEFORE_SEND && path.endsWith("/trade/order")) change();
            return super.checkedPost(path, payload, check);
        }

        void nextQuote() throws InterruptedException {
            var at = now();
            var price = SingleSymbolBenchmarkFixture.P;
            var tick = new MarketEvent.TickEvent(all.get(1L).symbol, price, price, price, price, at, at);
            assertThat(store.accept(tick)).isTrue();
            completions = new CountDownLatch(1);
            pulse.market(tick);
            assertThat(completions.await(4, TimeUnit.SECONDS)).isTrue();
            assertThat(failure.get()).isNull();
        }

        void refreshAfterCooldown(Instant due) throws InterruptedException {
            var at = due.plusMillis(1);
            baseMillis = java.time.Duration.between(SingleSymbolBenchmarkFixture.T, at).toMillis();
            started = System.nanoTime();
            var price = SingleSymbolBenchmarkFixture.P;
            String symbol = all.get(1L).symbol;
            assertThat(store.accept(new MarketEvent.TickEvent(symbol, price, price, price, price, at, at))).isTrue();
            assertThat(store.accept(book(symbol, at, true))).isTrue();
            completions = new CountDownLatch(1);
            engine.tick();
            assertThat(completions.await(4, TimeUnit.SECONDS)).isTrue();
            assertThat(failure.get()).isNull();
        }

        @Override JsonNode post(String path, Map<String,Object> payload) {
            var ack = super.post(path, payload);
            if (path.endsWith("/account/set-leverage")) {
                leverageWrites.incrementAndGet();
                if (phase == Change.LEVERAGE_ACK) change();
            }
            if (phase == Change.AFTER_SEND && path.endsWith("/trade/order")) change();
            return ack;
        }
    }

    @ParameterizedTest
    @EnumSource(Change.class)
    void revalidateChangesBetweenSizingAndFinalSubmission(Change phase) throws Exception {
        try (var terminal = new Terminal(phase)) {
            terminal.prepare();
            terminal.execute(0);
            var account = terminal.all.get(1L);
            assertThat(account.validDecision).isTrue();
            assertThat(terminal.injected.get()).isTrue();
            if (phase == Change.OTHER_OWNER || phase == Change.AFTER_SEND) {
                assertThat(account.posts).isOne();
                assertThat(account.checked).isOne();
                terminal.reconcile();
                assertThat(account.protectedCount).isEqualTo(5);
                return;
            }
            assertThat(account.posts).as("stale approval must not submit").isZero();
            assertThat(terminal.leverageWrites.get()).isEqualTo(phase == Change.LEVERAGE_ACK || phase == Change.BEFORE_SEND ? 1 : 0);
            assertThat(account.a.getPendingEntryJson()).isNull();
            assertThat(account.a.getLastSummary()).contains("ENTRY_ACCOUNT_CHANGED");
            var history = AuthUserContext.callAs(owner(1), () -> terminal.journal.timeline(null, 50));
            if (phase == Change.BEFORE_SEND) {
                assertThat(history).anyMatch(event -> "AUTHORIZED".equals(event.stage()));
            } else {
                assertThat(history).noneMatch(event -> "AUTHORIZED".equals(event.stage()));
            }
            assertThat(history).anyMatch(event -> "REJECTED".equals(event.stage()));
            assertThat(history).anyMatch(event -> "REJECTED".equals(event.stage())
                    && "ENTRY_ACCOUNT_CHANGED".equals(event.reason()));
            assertThat(account.a.getRevision()).isPositive();
            long previousDecision = account.decided;
            terminal.nextQuote();
            if (phase == Change.BEFORE_LEVERAGE || phase == Change.BEFORE_SEND) {
                // Both were already stopped at the gateway. Retain the existing 10s order-error cooldown.
                assertThat(account.a.getNextTradeAt()).isEqualTo(account.a.getLastRunAt().plusSeconds(10));
                assertThat(account.a.getLastDecision()).isEqualTo("ORDER_ERROR");
                assertThat(account.decided).isEqualTo(previousDecision);
                assertThat(account.posts).isZero();
                terminal.refreshAfterCooldown(account.a.getNextTradeAt());
            }
            assertThat(account.decided).isGreaterThan(previousDecision);
            assertThat(account.posts).isOne();
            assertThat(account.checked).isEqualTo(phase == Change.BEFORE_SEND ? 2 : 1);
            assertThat(history).extracting(event -> event.decisionId()).doesNotContain(account.entry.path("clOrdId").asText());
            terminal.reconcile();
            assertThat(account.protectedCount).isEqualTo(5);
        }
    }
}
