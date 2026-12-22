package com.example.quant.agent.platform;

import com.example.quant.account.OkxAccountBindingService;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.OkxProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.crypto.OkxRestResilience;
import com.example.quant.crypto.OkxSigner;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EntryReadDeadlineTest {
    private static final String BALANCE = "/api/v5/account/balance";
    private final HttpClient transport = mock(HttpClient.class);
    private final OkxRestClient client;
    private final AtomicInteger sent = new AtomicInteger();
    private final AtomicReference<Duration> timeout = new AtomicReference<>();
    private final Instant began = Instant.now();
    private final AtomicReference<Instant> now = new AtomicReference<>(began);
    private final SingleSymbolEntryRisk.SignalWindow window = new SingleSymbolEntryRisk.SignalWindow(
            began,began,began,began.minusSeconds(10),1,new BigDecimal(".25"),now::get);

    EntryReadDeadlineTest() throws Exception {
        var binding = mock(OkxAccountBindingService.class);
        when(binding.readOnlyCredentials()).thenAnswer(i -> {
            assertEquals("sim",AuthUserContext.currentUsername().orElseThrow());
            assertTrue(AuthUserContext.requiresBoundOkxAccount());
            return Optional.of(new OkxAccountBindingService.OkxCredentials("sim","test","fixture"));
        });
        var properties = new OkxProperties(new OkxProperties.Api("https://fixture.invalid","","",""),
                new OkxProperties.Websocket("","",0,0,0));
        var build = OkxRestClient.class.getDeclaredConstructor(OkxProperties.class,OkxAccountBindingService.class,
                OkxSigner.class,ObjectMapper.class,HttpClient.class,TradingMode.class);
        build.setAccessible(true);
        client = build.newInstance(properties,binding,new OkxSigner(),new ObjectMapper(),transport,TradingMode.DEMO);
        ReflectionTestUtils.setField(client,"resilience", OkxRestResilience.defaultInstance());
        ReflectionTestUtils.setField(client,"okxTimeOffsetExpiresAtMillis",Long.MAX_VALUE);
    }

    private void response(String first) throws Exception {
        when(transport.send(any(HttpRequest.class),org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenAnswer(call -> {
                    HttpRequest request = call.getArgument(0);
                    assertEquals("GET",request.method());
                    assertEquals("fixture.invalid",request.uri().getHost());
                    assertEquals("1",request.headers().firstValue("x-simulated-trading").orElseThrow());
                    assertTrue(request.headers().firstValue("OK-ACCESS-SIGN").isPresent());
                    timeout.set(request.timeout().orElseThrow());
                    boolean inject = sent.getAndIncrement()==0 && first!=null;
                    if (inject) now.set(began.plusMillis(1001));
                    @SuppressWarnings("unchecked") HttpResponse<String> reply = mock(HttpResponse.class);
                    when(reply.statusCode()).thenReturn(200);
                    when(reply.body()).thenReturn(inject ? first : "{\"code\":\"0\",\"data\":[]}");
                    return reply;
                });
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void expiredAfterExplicitRateLimitCannotIssueAnotherReadOnEitherWorker(boolean secondary) throws Exception {
        response("{\"code\":\"50011\",\"msg\":\"Rate limit\",\"data\":[]}");
        RuntimeException failure = null;
        try {
            AuthUserContext.withBoundOkxAccount("sim", () -> SingleSymbolEntryRisk.readPair("wallet",window,
                    () -> secondary ? null : client.privateGet(BALANCE),
                    () -> !secondary ? null : client.privateGet(BALANCE)));
        } catch (RuntimeException ex) { failure = ex; }
        assertEquals(1,sent.get());
        assertInstanceOf(SingleSymbolEntryRisk.SignalChanged.class,failure);
        assertTrue(failure.getMessage().startsWith("ENTRY_SIGNAL_STALE"));
    }

    @Test void remainingWindowBoundsOnlyTheEntryReadAndLeavesSubsequentAccountChecksAlone() throws Exception {
        response(null);
        now.set(began.plusMillis(850));
        AuthUserContext.withBoundOkxAccount("sim", () -> {
            SingleSymbolEntryRisk.readPair("wallet",window,() -> client.privateGet(BALANCE),() -> null);
            assertTrue(timeout.get().compareTo(Duration.ofMillis(151)) <= 0, timeout.get().toString());
            now.set(began.plusSeconds(3));
            client.privateGet(BALANCE);
            assertEquals(Duration.ofSeconds(8),timeout.get());
            return null;
        });
        assertEquals(2,sent.get());
    }

    @Test void quotaWaitCannotSpendTheRestOfTheTwoSecondPeriodOnAnExpiredSignal() throws Exception {
        response(null);
        String path = "/api/v5/account/config";
        AuthUserContext.withBoundOkxAccount("sim", () -> {
            for (int i=0;i<4;i++) client.privateGet(path);
            var start = Instant.now().minusMillis(775);
            var expiring = new SingleSymbolEntryRisk.SignalWindow(start,start,start,start.minusSeconds(10),1,
                    new BigDecimal(".25"),Instant::now);
            long before = System.nanoTime();
            RuntimeException failure = null;
            try { SingleSymbolEntryRisk.readPair("config_check",expiring,() -> client.privateGet(path),() -> null); }
            catch (RuntimeException ex) { failure=ex; }
            long elapsed = System.nanoTime()-before;
            System.out.println("SIMULATED_ENTRY_GET elapsed_ns="+elapsed+" wire_calls="+sent.get());
            assertEquals(4,sent.get());
            assertInstanceOf(SingleSymbolEntryRisk.SignalChanged.class,failure);
            assertTrue(elapsed < 1_000_000_000L);
            return null;
        });
    }
}
