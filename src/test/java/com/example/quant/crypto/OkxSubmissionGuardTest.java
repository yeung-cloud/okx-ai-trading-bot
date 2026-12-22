package com.example.quant.crypto;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.quant.account.OkxAccountBindingService;
import com.example.quant.config.OkxProperties;
import com.example.quant.okxtrade.OrderNotSubmittedException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

class OkxSubmissionGuardTest {
    private final HttpClient transport = mock(HttpClient.class);
    private final OkxRestResilience resilience = mock(OkxRestResilience.class);
    private final OkxRestClient client = new OkxRestClient(
            new OkxProperties(new OkxProperties.Api("https://fixture.invalid", "", "", ""), null),
            mock(OkxAccountBindingService.class), mock(OkxSigner.class), new ObjectMapper(), transport);

    private static HttpRequest post(String path) {
        return HttpRequest.newBuilder(URI.create("https://fixture.invalid" + path))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v5/trade/order", "/api/v5/trade/close-position"})
    void originalSignalMustRemainValidThroughTheLimiterWait(String path) {
        var valid = new AtomicBoolean(true);
        Runnable beforeSend = () -> {
            if (!valid.get()) throw new OrderNotSubmittedException("STALE", null);
        };
        client.configureResilience(resilience);
        when(resilience.execute(eq(path), eq("POST"), any())).thenAnswer(call -> {
            valid.set(false);
            return call.<Supplier<?>>getArgument(2).get();
        });
        var order = path.endsWith("/order") ? new ObjectMapper().createObjectNode()
                .put("clOrdId", "fixture").put("instId", "BTC-USDT-SWAP") : null;
        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(client, "send", post(path), beforeSend, order))
                .isInstanceOf(OrderNotSubmittedException.class).hasMessageContaining("STALE");
        verifyNoInteractions(transport);
    }

    @Test void exhaustedLocalLimitBeforeFirstWireAttemptDoesNotCreateAnUnknownOrder() {
        var limiter = new OkxRestResilience(null,java.time.Duration.ofMillis(1),1,java.time.Duration.ZERO);
        client.configureResilience(limiter);
        for (int i = 0; i < OkxRestResilience.EndpointGroup.TRADE.limitForPeriod(); i++) {
            limiter.execute("/api/v5/trade/orders-pending","GET", () -> "fixture");
        }
        var check = mock(Runnable.class);
        var order = new ObjectMapper().createObjectNode().put("clOrdId","fixture").put("instId","BTC-USDT-SWAP");
        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(client,"send",post("/api/v5/trade/order"),check,order))
                .isInstanceOf(OrderNotSubmittedException.class).hasMessageContaining("LOCAL_RATE_LIMIT");
        verifyNoInteractions(transport,check);
    }

    @Test void failingTransportAfterFinalApprovalRemainsAnUnknownOutcome() throws Exception {
        var check = mock(Runnable.class);
        var request = post("/api/v5/trade/order");
        when(transport.send(same(request), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenThrow(new IOException("response lost"));
        var payload = new ObjectMapper().createObjectNode().put("clOrdId", "fixture").put("instId", "BTC-USDT-SWAP");
        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(client, "send", request, check, payload))
                .isInstanceOf(IllegalStateException.class).isNotInstanceOf(OrderNotSubmittedException.class)
                .hasMessageContaining("response lost");
        var order = inOrder(check, transport);
        order.verify(check).run();
        order.verify(transport).send(same(request), any());
    }
}
