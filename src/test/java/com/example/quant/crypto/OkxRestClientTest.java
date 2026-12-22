package com.example.quant.crypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.quant.account.OkxAccountBindingService;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.okxtrade.OrderNotSubmittedException;
import com.example.quant.account.OkxCredentialCodec;
import com.example.quant.account.OkxCredentialStore;
import com.example.quant.account.StoredOkxCredential;
import com.example.quant.config.OkxProperties;
import com.example.quant.config.TradingProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.okxtrade.OkxApiRejectedException.DuplicateClientOrderIdException;
import com.example.quant.okxtrade.OkxRestOrderGateway;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;

class OkxRestClientTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"/api/v5/trade/order","/api/v5/account/set-leverage"})
    void accountRotationWhileTheSignedPayloadIsQueuedPreventsTheWrite(String path) throws Exception {
        var binding = mock(OkxAccountBindingService.class);
        when(binding.readOnlyCredentials()).thenReturn(
                Optional.of(new OkxAccountBindingService.OkxCredentials("first","fixture","a")),
                Optional.of(new OkxAccountBindingService.OkxCredentials("second","fixture","b")));
        var transport = mock(HttpClient.class);
        var client = new OkxRestClient(new OkxProperties(new OkxProperties.Api("https://fixture.invalid", "", "", ""),
                new OkxProperties.Websocket("", "", 0, 0, 0)), binding, new OkxSigner(), new ObjectMapper(), transport);
        org.springframework.test.util.ReflectionTestUtils.setField(client, "okxTimeOffsetExpiresAtMillis",Long.MAX_VALUE);
        AuthUserContext.runAs("alice", () -> assertThatThrownBy(() ->
                client.privatePost(path,Map.of("instId","BTC-USDT-SWAP","clOrdId","test"), () -> {}))
                .isInstanceOf(OrderNotSubmittedException.class).hasMessageContaining("BINDING_CHANGED"));
        org.mockito.Mockito.verifyNoInteractions(transport);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true,false})
    void onlyAConfirmedRateRejectCanAdvanceTheOrderTimestampAndEveryRetryRechecksExpiry(boolean expired) throws Exception {
        var transport = mock(HttpClient.class);
        var calls = new AtomicInteger();
        var checks = new AtomicInteger();
        var firstReplyAt = new AtomicReference<Instant>();
        when(transport.send(any(HttpRequest.class),ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenAnswer(call -> {
                    boolean first = calls.incrementAndGet() == 1;
                    @SuppressWarnings("unchecked") HttpResponse<String> reply = mock(HttpResponse.class);
                    when(reply.statusCode()).thenReturn(first ? 429 : 200);
                    when(reply.body()).thenReturn(first ? "{\"code\":\"50011\",\"data\":[]}"
                            : "{\"code\":\"0\",\"data\":[{\"ordId\":\"1\",\"sCode\":\"0\",\"clOrdId\":\"single\"}]}");
                    if (first) firstReplyAt.set(Instant.now());
                    return reply;
                });
        var pulse = new com.example.quant.latency.ExecutionPulse();
        var client = new OkxRestClient(new OkxProperties(new OkxProperties.Api("https://fixture.invalid","","",""),
                new OkxProperties.Websocket("", "", 0, 0, 0)), bindingService(), new OkxSigner(),
                new ObjectMapper(), transport, TradingMode.DEMO);
        client.configureResilience(new OkxRestResilience(null,java.time.Duration.ofMillis(30),3,java.time.Duration.ofSeconds(1)));
        org.springframework.test.util.ReflectionTestUtils.setField(client,"okxTimeOffsetExpiresAtMillis",Long.MAX_VALUE);
        org.springframework.test.util.ReflectionTestUtils.setField(client,"pulse",pulse);
        try (var monitor = new com.example.quant.latency.ExecutionTelemetry(pulse,
                new TradingProperties(TradingMode.DEMO,true,60,false),mock(com.example.quant.latency.TimingStore.class))) {
            try (var span = pulse.begin(null,"Alice",3L,"ETH-USDT-SWAP",false)) {
                com.example.quant.latency.ExecutionSpan.submissionStart();
                Runnable post = () -> client.privatePost("/api/v5/trade/order",Map.of("clOrdId","single"),() -> {
                    if (checks.incrementAndGet()>1 && expired) throw new OrderNotSubmittedException("SIGNAL_EXPIRED",null);
                });
                if (expired) {
                    assertThatThrownBy(post::run).isInstanceOf(OrderNotSubmittedException.class);
                    com.example.quant.latency.ExecutionSpan.finish("REJECTED","SIGNAL_EXPIRED");
                } else {
                    post.run();
                    com.example.quant.latency.ExecutionSpan.finish("ACK",null);
                }
            }
            assertThat(checks).hasValue(2);
            assertThat(calls).hasValue(expired ? 1 : 2);
            var dashboard = monitor.snapshot("Alice",null);
            assertThat(dashboard.counters()).containsEntry("exchange_limited",1L);
            assertThat(monitor.snapshot("Bob",null).counters()).doesNotContainKey("exchange_limited");
            var t = dashboard.traces().get(0);
            assertThat(t.stages().get("rate_limit_wait")).isPositive();
            if (expired) {
                assertThat(t.timestamps().get("orderSubmittedAt")).isBeforeOrEqualTo(firstReplyAt.get());
                assertThat(t.timestamps()).doesNotContainKey("exchangeAcknowledgedAt");
            } else {
                assertThat(t.timestamps().get("firstOrderAttemptAt")).isBeforeOrEqualTo(firstReplyAt.get());
                assertThat(t.timestamps().get("orderSubmittedAt")).isAfter(firstReplyAt.get());
                assertThat(t.timestamps().get("exchangeAcknowledgedAt")).isAfterOrEqualTo(t.timestamps().get("orderSubmittedAt"));
            }
        }
    }

    @Test void onlyVerifiedUidFromTheMatchingSignedResponseChangesPendingAlgoAdmission() throws Exception {
        var transport = mock(HttpClient.class);
        var sends = new AtomicInteger();
        var binding = mock(OkxAccountBindingService.class);
        var active = new AtomicReference<>("owner-a");
        when(binding.readOnlyCredentials()).thenAnswer(call -> Optional.of(
                new OkxAccountBindingService.OkxCredentials(active.get(),"example","example")));
        when(transport.send(any(HttpRequest.class),ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenAnswer(call -> {
                    sends.incrementAndGet();
                    HttpRequest wire = call.getArgument(0);
                    assertThat(wire.headers().firstValue("x-simulated-trading")).contains("1");
                    String key = wire.headers().firstValue("OK-ACCESS-KEY").orElseThrow();
                    String uid = key.equals("owner-b") ? "102":"101";
                    @SuppressWarnings("unchecked") HttpResponse<String> reply = mock(HttpResponse.class);
                    when(reply.statusCode()).thenReturn(200);
                    when(reply.body()).thenReturn(wire.uri().getPath().endsWith("/config")
                            ? "{\"code\":\"0\",\"data\":[{\"uid\":\""+uid+"\",\"posMode\":\"net_mode\"}]}"
                            : "{\"code\":\"0\",\"data\":[]}");
                    return reply;
                });
        var client = new OkxRestClient(new OkxProperties(new OkxProperties.Api("https://fixture.invalid","","",""),
                new OkxProperties.Websocket("", "", 0, 0, 0)), binding, new OkxSigner(),new ObjectMapper(),transport,TradingMode.DEMO);
        client.configureResilience(new OkxRestResilience(null,java.time.Duration.ofMillis(10),1,java.time.Duration.ZERO));
        org.springframework.test.util.ReflectionTestUtils.setField(client,"okxTimeOffsetExpiresAtMillis",Long.MAX_VALUE);
        String path = "/api/v5/trade/orders-algo-pending?ordType=conditional";
        AuthUserContext.runAs("alice",() -> {
            client.privateGet("/api/v5/account/config");
            for (int i=0;i<20;i++) client.privateGet(path);
            active.set("owner-b");
            assertThatThrownBy(() -> client.privateGet(path)).isInstanceOf(io.github.resilience4j.ratelimiter.RequestNotPermitted.class);
            client.privateGet("/api/v5/account/config");
            client.privateGet(path);
            active.set("owner-a-secondary");
            client.privateGet("/api/v5/account/config");
            assertThatThrownBy(() -> client.privateGet(path)).isInstanceOf(io.github.resilience4j.ratelimiter.RequestNotPermitted.class);
        });
        assertThat(sends).hasValue(24);
    }

    @Test void coldClockReadIsSingleFlightWithoutHoldingTheClientMonitorAndDoesNotBackdateSignatures()
            throws Exception {
        var held = new java.util.concurrent.atomic.AtomicBoolean();
        var reads = new AtomicInteger();
        var serverTime = new java.util.concurrent.atomic.AtomicLong();
        var ready = new java.util.concurrent.CountDownLatch(6);
        var client = new OkxRestClient() {
            @Override public com.fasterxml.jackson.databind.JsonNode publicGet(String path) {
                assertThat(path).isEqualTo("/api/v5/public/time");
                reads.incrementAndGet();
                held.set(Thread.holdsLock(this));
                java.util.concurrent.locks.LockSupport.parkNanos(90_000_000);
                serverTime.set(System.currentTimeMillis() - 5000);
                return new ObjectMapper().valueToTree(Map.of("code","0","data",
                        java.util.List.of(Map.of("ts", Long.toString(serverTime.get())))));
            }
        };
        var executor = java.util.concurrent.Executors.newFixedThreadPool(6);
        try {
            var times = new java.util.ArrayList<java.util.concurrent.Future<Instant>>();
            for (int i=0; i<6; i++) times.add(executor.submit(() -> {
                ready.countDown();
                assertThat(ready.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                return Instant.parse(org.springframework.test.util.ReflectionTestUtils
                        .<String>invokeMethod(client, "okxTimestamp"));
            }));
            for (var time : times) {
                var signed = time.get(3, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(signed.toEpochMilli()).isGreaterThanOrEqualTo(serverTime.get());
            }
            assertThat(reads).hasValue(1);
            assertThat(held).isFalse();
            var range = client.marketTimeWindow();
            assertThat(range).isNotNull();
            assertThat(range.earliest()).isBeforeOrEqualTo(range.latest());
            assertThat(range.latest()).isAfterOrEqualTo(Instant.ofEpochMilli(serverTime.get()));
            assertThat(range.earliest()).isBefore(Instant.now().minusSeconds(2));
        } finally { executor.shutdownNow(); }
    }

    @Test void activeClockRefreshKeepsAValidOffsetAvailableAndIsIdleBeforeAnyPrivateActivity() throws Exception {
        var reads = new AtomicInteger();
        var refreshing = new java.util.concurrent.CountDownLatch(1);
        var resume = new java.util.concurrent.CountDownLatch(1);
        var client = new OkxRestClient() {
            @Override public com.fasterxml.jackson.databind.JsonNode publicGet(String path) {
                int n = reads.incrementAndGet();
                if (n > 1) {
                    refreshing.countDown();
                    try { assertThat(resume.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue(); }
                    catch (InterruptedException ex) { throw new IllegalStateException(ex); }
                }
                return new ObjectMapper().valueToTree(Map.of("code","0","data",
                        java.util.List.of(Map.of("ts", Long.toString(System.currentTimeMillis() - 5000)))));
            }
        };
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(client, "refreshClock");
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(client, "okxTimestamp");
        assertThat(reads).hasValue(1);
        org.springframework.test.util.ReflectionTestUtils.setField(client, "okxTimeOffsetExpiresAtMillis",
                System.currentTimeMillis() + 10_000);
        try {
            for (int i=0; i<6; i++) org.springframework.test.util.ReflectionTestUtils.invokeMethod(client, "refreshClock");
            assertThat(refreshing.await(1, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var signed = Instant.parse(org.springframework.test.util.ReflectionTestUtils
                    .<String>invokeMethod(client, "okxTimestamp"));
            assertThat(System.currentTimeMillis()-signed.toEpochMilli()).isBetween(4900L,5100L);
            assertThat(reads).hasValue(2);
        } finally {
            resume.countDown();
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(client, "stopClock");
        }
    }

    @Test void balanceDeltaDuringLastCredentialReadInvalidatesTheApprovedWire() {
        var pulse = new com.example.quant.latency.ExecutionPulse();
        var reads = new AtomicInteger();
        var binding = mock(OkxAccountBindingService.class);
        when(binding.readOnlyCredentials()).thenAnswer(inv -> {
            if (reads.incrementAndGet() == 2)
                pulse.account("alice",null,"BALANCE",null,java.time.Instant.now());
            return Optional.of(new OkxAccountBindingService.OkxCredentials("test","s","p"));
        });
        var transport = mock(HttpClient.class);
        var mapper = new ObjectMapper();
        var client = new OkxRestClient(new OkxProperties(new OkxProperties.Api("https://fixture.invalid","","",""),
                new OkxProperties.Websocket("","",0,0,0)),binding,new OkxSigner(),mapper,transport,TradingMode.DEMO);
        org.springframework.test.util.ReflectionTestUtils.setField(client,"okxTimeOffsetExpiresAtMillis",Long.MAX_VALUE);
        var properties = new TradingProperties(TradingMode.DEMO,true,120,false);
        var gateway = new OkxRestOrderGateway(client,properties);
        var readiness = new com.example.quant.system.TradingReadinessService();
        readiness.update(com.example.quant.system.TradingEngineState.READY,"READY");
        var risk = mock(com.example.quant.agent.platform.PreTradeRiskEngine.class);
        var payload = Map.<String,Object>of("instId","BTC-USDT-SWAP","side","buy","sz","1","clOrdId","stable");
        when(risk.verify(payload,TradingMode.DEMO)).thenReturn(
                new com.example.quant.agent.platform.PreTradeRiskEngine.Approval(Map.of("price","100"),()->{}));
        var data = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:h2:mem:wire_" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1","sa","");
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("db/migration/V87__decision_journal.sql")).execute(data);
        var journal = new com.example.quant.agent.journal.DecisionJournal(new org.springframework.jdbc.core.JdbcTemplate(data),
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(data),mapper,properties);
        org.springframework.test.util.ReflectionTestUtils.setField(gateway,"tradingReadinessService",readiness);
        org.springframework.test.util.ReflectionTestUtils.setField(gateway,"entryRisk",risk);
        org.springframework.test.util.ReflectionTestUtils.setField(gateway,"journal",journal);
        org.springframework.test.util.ReflectionTestUtils.setField(gateway,"pulse",pulse);
        try {
            AuthUserContext.runAs("alice",() -> {
                gateway.prepareEntry("stable","BTC-USDT-SWAP","LONG",2L,Map.of("price",100));
                assertThatThrownBy(() -> gateway.placeOrder(payload))
                        .isInstanceOf(OrderNotSubmittedException.class).hasMessageContaining("ENTRY_ACCOUNT_CHANGED");
            });
            assertThat(reads).hasValue(2);
            org.mockito.Mockito.verifyNoInteractions(transport);
        } finally { org.springframework.test.util.ReflectionTestUtils.invokeMethod(journal,"shutdown"); }
    }

    @Test void unbindDuringFinalChecksCannotReachTransport() throws Exception {
        var binding = mock(OkxAccountBindingService.class);
        var active = new AtomicReference<>(Optional.of(new OkxAccountBindingService.OkxCredentials("test","s","p")));
        when(binding.readOnlyCredentials()).thenAnswer(call -> active.get());
        var transport = mock(HttpClient.class);
        var client = new OkxRestClient(new OkxProperties(new OkxProperties.Api("https://fixture.invalid", "", "", ""),
                new OkxProperties.Websocket("", "", 0, 0, 0)),binding,new OkxSigner(),new ObjectMapper(),transport);
        org.springframework.test.util.ReflectionTestUtils.setField(client,"okxTimeOffsetExpiresAtMillis",Long.MAX_VALUE);
        AuthUserContext.runAs("alice", () -> assertThatThrownBy(() ->
                client.privatePost("/api/v5/trade/order",Map.of("clOrdId","test"), () -> active.set(Optional.empty())))
                .isInstanceOf(OrderNotSubmittedException.class).hasMessageContaining("BINDING_CHANGED"));
        org.mockito.Mockito.verifyNoInteractions(transport);
    }

    @Test
    void unbindBetweenRiskCheckAndSubmissionNeverUsesSystemCredentials() {
        var binding = mock(OkxAccountBindingService.class);
        var bound = new AtomicReference<>(Optional.of(new OkxAccountBindingService.OkxCredentials("fixture", "s", "p")));
        when(binding.readOnlyCredentials()).thenAnswer(i -> bound.get());
        var transport = mock(HttpClient.class);
        var client = new OkxRestClient(new OkxProperties(new OkxProperties.Api("https://fixture.invalid", "system", "s", "p"),
                new OkxProperties.Websocket("", "", 0, 0, 0)), binding, new OkxSigner(), new ObjectMapper(), transport);
        AuthUserContext.withBoundOkxAccount("alice", () -> {
            assertThat(client.hasCredentials()).isTrue();
            bound.set(Optional.empty());
            assertThat(client.hasCredentials()).isFalse();
            assertThatThrownBy(() -> client.privateGet("/fixture")).hasMessageContaining("not bound");
            assertThatThrownBy(() -> client.privatePost("/fixture", Map.of())).isInstanceOf(OrderNotSubmittedException.class);
            assertThatThrownBy(() -> AuthUserContext.callAs("bob", client::hasCredentials))
                    .hasMessage("OKX account owner changed");
            return null;
        });
        AuthUserContext.runAs("alice", () -> {
            assertThat(client.hasCredentials()).isFalse();
            assertThatThrownBy(() -> client.privatePost("/fixture", Map.of())).isInstanceOf(OrderNotSubmittedException.class);
        });
        org.mockito.Mockito.verifyNoInteractions(transport);
        assertThat(client.hasCredentials()).isTrue(); // The independent system scope still resolves its config.
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "{\"code\":\"50004\",\"msg\":\"API endpoint request timeout\",\"data\":[]}",
            "{\"code\":\"1\",\"data\":[{\"sCode\":\"50004\",\"sMsg\":\"timeout\"}]}"})
    void timeoutResponseDoesNotMeanExchangeRejection(String response) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v5/public/time", exchange -> {
            byte[] body = "{\"code\":\"0\",\"data\":[{\"ts\":\"1700000000123\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body); exchange.close();
        });
        server.createContext("/timeout", exchange -> {
            byte[] body = response.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body); exchange.close();
        });
        server.start();
        try {
            assertThatThrownBy(() -> clientFor(server).privatePost("/timeout", Map.of("clOrdId", "timeout-test")))
                    .isNotInstanceOf(com.example.quant.okxtrade.OkxApiRejectedException.class)
                    .hasMessageContaining("50004");
        } finally {
            server.stop(0);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', value = {
            "200 | {\"code\":\"51016\",\"msg\":\"Duplicate client order ID\",\"data\":[]}",
            "200 | {\"code\":\"1\",\"data\":[{\"sCode\":\"51016\",\"sMsg\":\"Duplicate client order ID\"}]}",
            "400 | {\"code\":\"1\",\"data\":[{\"sCode\":\"51016\",\"sMsg\":\"Duplicate client order ID\"}]}"})
    void duplicateClientIdResponseRequiresRecovery(int status, String response) throws Exception {
        HttpClient transport = mock(HttpClient.class);
        @SuppressWarnings("unchecked")
        HttpResponse<String> reply = mock(HttpResponse.class);
        when(reply.statusCode()).thenReturn(status);
        when(reply.body()).thenReturn(response);
        when(transport.send(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenReturn(reply);
        OkxRestClient client = new OkxRestClient(
                new OkxProperties(new OkxProperties.Api("http://mock.invalid", "", "", ""),
                        new OkxProperties.Websocket("", "", 0, 0, 0)),
                mock(OkxAccountBindingService.class), new OkxSigner(), new ObjectMapper(), transport);

        assertThatThrownBy(() -> client.publicGet("/response-fixture"))
                .isInstanceOf(DuplicateClientOrderIdException.class)
                .hasMessageContaining("51016");
        verify(transport).send(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<String>>any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', value = {
            "429 | {\"code\":\"51016\",\"data\":[]} | 1",
            "429 | {\"code\":\"1\",\"data\":[{\"sCode\":\"51016\"}]} | 1",
            "429 | {\"code\":\"50004\",\"data\":[]} | 1",
            "429 | {\"code\":\"0\",\"data\":[{\"sCode\":\"0\",\"ordId\":\"123\"}]} | 1",
            "429 | {\"code\":\"50011\",\"data\":[{\"sCode\":\"0\"}]} | 1",
            "200 | {\"code\":\"50004\",\"data\":[{\"sCode\":\"50011\"}]} | 1",
            "200 | {\"code\":\"51008\",\"msg\":\"rate limit code=50011\"} | 1",
            "200 | {\"code\":\"1\",\"data\":[{\"sCode\":\"50011\"},{\"sCode\":\"0\"}]} | 1",
            "200 | {\"code\":\"1\",\"data\":[{\"sCode\":\"50011\",\"clOrdId\":\"foreign\"}]} | 1",
            "429 | {\"code\":\"1\",\"data\":[{\"sCode\":\"50011\",\"clOrdId\":\"foreign\"}]} | 1",
            "200 | {\"code\":\"1\",\"data\":[{\"sCode\":\"51008\",\"clOrdId\":\"foreign\"}]} | 1",
            "200 | {\"code\":\"1\",\"data\":[{\"sCode\":\"51008\",\"instId\":\"foreign\"}]} | 1",
            "200 | {\"code\":\"1\",\"data\":[{\"sCode\":\"50011\",\"clOrdId\":\"unit\"}]} | 3",
            "200 | {\"code\":\"1\",\"data\":[{\"sCode\":\"50011\"},{\"sCode\":\"50011\"}]} | 1",
            "200 | {\"code\":\"50011\",\"data\":[]} | 3",
            "429 | {\"code\":\"50011\",\"data\":[]} | 3"})
    void resilienceOnlyRetriesAConfirmedExchangeRateRejection(int status,String json,int expected) throws Exception {
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger checks = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v5/public/time", exchange -> {
            byte[] body = "{\"code\":\"0\",\"data\":[{\"ts\":\"1700000000123\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body); exchange.close();
        });
        server.createContext("/api/v5/trade/order", exchange -> {
            writes.incrementAndGet();
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body); exchange.close();
        });
        server.start();
        try {
            var client = clientFor(server);
            client.configureResilience(new OkxRestResilience(null,java.time.Duration.ofMillis(1),3,
                    java.time.Duration.ofSeconds(1)));
            var thrown = org.assertj.core.api.Assertions.catchThrowable(() -> client.privatePost(
                    "/api/v5/trade/order", Map.of("clOrdId","unit","instId","BTC-USDT-SWAP"),checks::incrementAndGet));
            assertThat(thrown).isInstanceOf(IllegalStateException.class);
            if (json.contains("51016")) assertThat(thrown).isInstanceOf(DuplicateClientOrderIdException.class);
            if (json.contains("foreign")) assertThat(thrown)
                    .isNotInstanceOf(com.example.quant.okxtrade.OkxApiRejectedException.class)
                    .hasMessageContaining("IDENTITY_CONFLICT");
            if (json.contains("50004")) assertThat(thrown).isNotInstanceOf(com.example.quant.okxtrade.OkxApiRejectedException.class);
            assertThat(writes.get()).isEqualTo(expected);
            assertThat(checks.get()).isEqualTo(expected);
        } finally { server.stop(0); }
    }

    @Test
    void tradingWritesFailClosedWithoutRetrying429Or500() throws Exception {
        AtomicInteger rateLimitedCalls = new AtomicInteger();
        AtomicInteger serverErrorCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v5/public/time", exchange -> {
            byte[] body = "{\"code\":\"0\",\"data\":[{\"ts\":\"1700000000123\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/rate-limited", exchange -> {
            rateLimitedCalls.incrementAndGet();
            byte[] body = "{\"code\":\"50011\",\"msg\":\"Rate limit reached\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(429, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/server-error", exchange -> {
            serverErrorCalls.incrementAndGet();
            byte[] body = "temporary failure".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(500, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            OkxRestClient client = clientFor(server);

            assertThatThrownBy(() -> client.privatePost("/rate-limited", Map.of("clOrdId", "stable-1")))
                    .hasMessageContaining("OKX HTTP 429");
            assertThatThrownBy(() -> client.privatePost("/server-error", Map.of("clOrdId", "stable-2")))
                    .hasMessageContaining("OKX HTTP 500");

            assertThat(rateLimitedCalls).hasValue(1);
            assertThat(serverErrorCalls).hasValue(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void malformedTradingResponseFailsClosed() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v5/public/time", exchange -> {
            byte[] body = "{\"code\":\"0\",\"data\":[{\"ts\":\"1700000000123\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/malformed", exchange -> {
            calls.incrementAndGet();
            byte[] body = "not-json".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            OkxRestClient client = clientFor(server);

            assertThatThrownBy(() -> client.privatePost("/malformed", Map.of("clOrdId", "stable-3")))
                    .hasMessageContaining("OKX request failed");
            assertThat(calls).hasValue(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void connectionResetDuringTradingWriteFailsWithoutRetry() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v5/public/time", exchange -> {
            byte[] body = "{\"code\":\"0\",\"data\":[{\"ts\":\"1700000000123\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/reset", exchange -> {
            calls.incrementAndGet();
            exchange.close();
        });
        server.start();
        try {
            OkxRestClient client = clientFor(server);

            assertThatThrownBy(() -> client.privatePost("/reset", Map.of("clOrdId", "stable-4")))
                    .hasMessageContaining("OKX request failed");
            assertThat(calls).hasValue(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void demoPrivateRequestsCarrySimulatedTradingHeaderWhileLiveRequestsDoNot() throws Exception {
        AtomicReference<String> demoHeader = new AtomicReference<>();
        AtomicReference<String> liveHeader = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v5/public/time", exchange -> {
            byte[] body = "{\"code\":\"0\",\"data\":[{\"ts\":\"1700000000123\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/demo", exchange -> {
            demoHeader.set(exchange.getRequestHeaders().getFirst("x-simulated-trading"));
            byte[] body = "{\"code\":\"0\",\"data\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/live", exchange -> {
            liveHeader.set(exchange.getRequestHeaders().getFirst("x-simulated-trading"));
            byte[] body = "{\"code\":\"0\",\"data\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            OkxProperties properties = new OkxProperties(
                    new OkxProperties.Api("http://127.0.0.1:" + server.getAddress().getPort(), "", "", ""),
                    new OkxProperties.Websocket("", "", 0, 0, 0));
            OkxRestClient demo = new OkxRestClient(properties, bindingService(), new OkxSigner(),
                    new ObjectMapper(), HttpClient.newHttpClient(), TradingMode.DEMO);
            OkxRestClient live = new OkxRestClient(properties, bindingService(), new OkxSigner(),
                    new ObjectMapper(), HttpClient.newHttpClient(), TradingMode.LIVE);

            demo.privateGet("/demo");
            live.privateGet("/live");

            assertThat(demoHeader.get()).isEqualTo("1");
            assertThat(liveHeader.get()).isNull();
        } finally {
            server.stop(0);
        }
    }
    @Test
    void privateRequestUsesOkxServerTimeForTimestampHeader() throws Exception {
        long okxServerMillis = 1_700_000_000_123L;
        AtomicReference<String> capturedTimestamp = new AtomicReference<>("");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v5/public/time", exchange -> {
            byte[] body = ("{\"code\":\"0\",\"data\":[{\"ts\":\"" + okxServerMillis + "\"}]}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/api/v5/account/balance", exchange -> {
            capturedTimestamp.set(exchange.getRequestHeaders().getFirst("OK-ACCESS-TIMESTAMP"));
            byte[] body = "{\"code\":\"0\",\"data\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            OkxRestClient client = new OkxRestClient(
                    new OkxProperties(
                            new OkxProperties.Api("http://127.0.0.1:" + server.getAddress().getPort(), "", "", ""),
                            new OkxProperties.Websocket("", "", 0, 0, 0)
                    ),
                    bindingService(),
                    new OkxSigner(),
                    new ObjectMapper(),
                    HttpClient.newHttpClient()
            );

            client.privateGet("/api/v5/account/balance");

            long signedMillis = Instant.parse(capturedTimestamp.get()).toEpochMilli();
            assertThat(Math.abs(signedMillis - okxServerMillis)).isLessThan(5_000L);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void failedOkxResponseIncludesPerOperationMessage() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v5/public/time", exchange -> {
            byte[] body = "{\"code\":\"0\",\"data\":[{\"ts\":\"1700000000123\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/api/v5/trade/order", exchange -> {
            byte[] body = """
                    {"code":"1","msg":"All operations failed","data":[{"sCode":"51008","sMsg":"Order failed. Insufficient balance."}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            OkxRestClient client = new OkxRestClient(
                    new OkxProperties(
                            new OkxProperties.Api("http://127.0.0.1:" + server.getAddress().getPort(), "", "", ""),
                            new OkxProperties.Websocket("", "", 0, 0, 0)
                    ),
                    bindingService(),
                    new OkxSigner(),
                    new ObjectMapper(),
                    HttpClient.newHttpClient()
            );

            assertThatThrownBy(() -> client.privatePost("/api/v5/trade/order", Map.of("instId", "BTC-USDT-SWAP")))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("All operations failed")
                    .hasMessageContaining("51008")
                    .hasMessageContaining("Insufficient balance");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void cancelAlgoGatewayPostsArrayPayloadRequiredByOkx() throws Exception {
        AtomicReference<String> capturedBody = new AtomicReference<>("");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v5/public/time", exchange -> {
            byte[] body = "{\"code\":\"0\",\"data\":[{\"ts\":\"1700000000123\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/api/v5/trade/cancel-algos", exchange -> {
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = "{\"code\":\"0\",\"data\":[{\"algoClOrdId\":\"lc123SL\",\"sCode\":\"0\",\"sMsg\":\"\"}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            OkxRestClient client = new OkxRestClient(
                    new OkxProperties(
                            new OkxProperties.Api("http://127.0.0.1:" + server.getAddress().getPort(), "", "", ""),
                            new OkxProperties.Websocket("", "", 0, 0, 0)
                    ),
                    bindingService(),
                    new OkxSigner(),
                    new ObjectMapper(),
                    HttpClient.newHttpClient()
            );
            OkxRestOrderGateway gateway = new OkxRestOrderGateway(
                    client,
                    new TradingProperties("SEMI_AUTO", true, true, 120, false)
            );

            gateway.cancelAlgoOrder(Map.of("instId", "BTC-USDT-SWAP", "algoClOrdId", "lc123SL"));

            assertThat(capturedBody.get()).startsWith("[");
            assertThat(capturedBody.get()).contains("\"instId\":\"BTC-USDT-SWAP\"");
            assertThat(capturedBody.get()).contains("\"algoClOrdId\":\"lc123SL\"");
        } finally {
            server.stop(0);
        }
    }

    private static OkxAccountBindingService bindingService() {
        return new OkxAccountBindingService(
                new TradingProperties("SEMI_AUTO", true, false, 120, false),
                new FixedOkxCredentialStore(),
                new PlainOkxCredentialCodec()
        );
    }

    private static OkxRestClient clientFor(HttpServer server) {
        return new OkxRestClient(
                new OkxProperties(
                        new OkxProperties.Api("http://127.0.0.1:" + server.getAddress().getPort(), "", "", ""),
                        new OkxProperties.Websocket("", "", 0, 0, 0)
                ),
                bindingService(),
                new OkxSigner(),
                new ObjectMapper(),
                HttpClient.newHttpClient(),
                TradingMode.DEMO
        );
    }

    private static final class FixedOkxCredentialStore implements OkxCredentialStore {
        @Override
        public Optional<StoredOkxCredential> findActive(String username) {
            return Optional.of(new StoredOkxCredential("key", "secret", "passphrase", "key"));
        }

        @Override
        public void saveActive(String username, StoredOkxCredential credential) {
            // 测试只关心签名请求；生产存储会在这里持久化旧凭据格式迁移。
        }

        @Override
        public void deleteActive(String username) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class PlainOkxCredentialCodec implements OkxCredentialCodec {
        @Override
        public String encode(String value) {
            return value;
        }

        @Override
        public String decode(String value) {
            return value;
        }
    }
}
