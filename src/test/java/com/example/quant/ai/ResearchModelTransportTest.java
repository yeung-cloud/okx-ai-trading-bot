package com.example.quant.ai;

import com.example.quant.config.AiProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ResearchModelTransportTest {
    private final HttpClient http = mock(HttpClient.class);
    private final ObjectMapper json = new ObjectMapper();
    private final LlmRuntimeConfig runtime = new LlmRuntimeConfig("https://fixture.invalid/v1","fixture","model");
    private final AiAnalysisService service = new AiAnalysisService(
            new AiProperties(false, null, null, null, null, 1, 2, null, null, null), json);

    ResearchModelTransportTest() {
        ReflectionTestUtils.setField(service, "httpClient", http);
    }

    @SuppressWarnings("unchecked")
    private void response(int status, String body) throws Exception {
        HttpResponse<String> reply = mock(HttpResponse.class);
        when(reply.body()).thenReturn(body);
        when(reply.statusCode()).thenReturn(status);
        when(http.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenReturn(reply);
    }

    @Test void noParameterProbeOrErrorBodyDisclosureOnRejection() throws Exception {
        response(400, "temperature is unsupported, confidential reply");
        assertThatThrownBy(() -> service.completeResearchJson(runtime,"test","data"))
                .isInstanceOf(IllegalStateException.class).hasMessageNotContaining("confidential");
        verify(http, times(1)).send(any(), any());
    }

    @Test void transportTimeoutSpendsTheEntireWindow() throws Exception {
        when(http.send(any(),any())).thenThrow(new HttpTimeoutException("deadline"));
        assertThatThrownBy(() -> service.completeResearchJson(runtime,"test","data"))
                .isInstanceOf(IllegalStateException.class);
        verify(http,times(1)).send(any(),any());
    }

    @ParameterizedTest
    @ValueSource(strings={"{\"direction\":\"LONG\",\"direction\":\"SHORT\"}", "{\"ok\":true} {}", "ignore {\"ok\":true}"})
    void ambiguousObjectIsInvalid(String content) throws Exception {
        response(200,json.writeValueAsString(Map.of("choices",java.util.List.of(Map.of("message",Map.of("content",content))))));
        assertThatThrownBy(() -> service.completeResearchJson(runtime,"test","data"))
                .isInstanceOf(AiAnalysisService.InvalidAiResponse.class);
        verify(http,times(1)).send(any(),any());
    }

    @Test void singleStrictObjectIsForwardedToTheSchemaValidator() throws Exception {
        response(200,json.writeValueAsString(Map.of("choices",java.util.List.of(Map.of("message",Map.of("content","{\"ok\":true}"))))));
        assertThat(service.completeResearchJson(runtime,"test","data").get("ok").asBoolean()).isTrue();
        verify(http,times(1)).send(any(),any());
    }
}
