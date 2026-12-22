package com.example.quant.account;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.quant.config.TradingMode;
import com.example.quant.account.dto.AccountSummary;
import com.example.quant.config.TradingProperties;
import com.example.quant.crypto.OkxRestClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class AccountSnapshotServiceTest {
    @Test
    void finalBalanceReadsBothRiskLimitsFromOneStrictResponsePerAttempt() throws Exception {
        var mapper = new ObjectMapper();
        var client = org.mockito.Mockito.mock(OkxRestClient.class);
        var first = mapper.readTree("""
                {"code":"0","data":[{"totalEq":"500","availEq":"25",
                 "details":[{"ccy":"BTC","availEq":"3"},{"ccy":"USDT","availEq":"120","availBal":"80"}]}]}
                """);
        var second = mapper.readTree("""
                {"code":"0","data":[{"totalEq":"500","availEq":"0",
                 "details":[{"ccy":"USDT","availEq":"120","availBal":"80"}]}]}
                """);
        org.mockito.Mockito.when(client.privateGet("/api/v5/account/balance")).thenReturn(first,second);
        var service = new AccountSnapshotService(client);
        var accepted = service.verifiedFunds();
        assertThat(accepted.equity()).isEqualByComparingTo("500");
        assertThat(accepted.availableUsdt()).isEqualByComparingTo("120");
        assertThat(accepted.singleAvailableUsdt()).isEqualByComparingTo("80");
        org.mockito.Mockito.verify(client).privateGet("/api/v5/account/balance");
        var exhausted = service.verifiedFunds();
        assertThat(exhausted.equity()).isEqualByComparingTo("500");
        assertThat(exhausted.availableUsdt()).isZero();
        assertThat(exhausted.singleAvailableUsdt()).isZero();
        org.mockito.Mockito.verify(client,org.mockito.Mockito.times(2)).privateGet("/api/v5/account/balance");
        org.mockito.Mockito.verifyNoMoreInteractions(client);
    }

    @Test
    void missingOrAmbiguousAvailableMoneyNeverFallsBackToCashOrCurrencyEquity() throws Exception {
        var mapper = new ObjectMapper();
        for (String details : List.of("[]",
                "[{\"ccy\":\"USDT\",\"cashBal\":\"80\",\"eq\":\"75\"}]",
                "[{\"ccy\":\"USDT\",\"availEq\":\"bad\",\"availBal\":\"80\"}]",
                "[{\"ccy\":\"USDT\",\"availBal\":\"80\"},{\"ccy\":\"USDT\",\"availBal\":\"0\"}]")) {
            var wire = mapper.readTree("{\"code\":\"0\",\"data\":[{\"totalEq\":\"500\",\"availEq\":\"200\",\"details\":"
                    + details + "}]}");
            var funds = new AccountSnapshotService(new FixedRestClient(wire)).verifiedFunds();
            assertThat(funds.equity()).isEqualByComparingTo("500");
            assertThat(funds.availableUsdt()).isNull();
            assertThat(funds.singleAvailableUsdt()).isNull();
        }
        var partial = mapper.readTree("""
                {"code":"0","data":[{"totalEq":"500","details":[{"ccy":"USDT","availEq":"99","availBal":"bad"}]}]}
                """);
        var funds = new AccountSnapshotService(new FixedRestClient(partial)).verifiedFunds();
        assertThat(funds.availableUsdt()).isEqualByComparingTo("99");
        assertThat(funds.singleAvailableUsdt()).isNull();
    }

    @Test
    void availableCashCannotRescueAMissingOrInvalidTotalEquity() throws Exception {
        for (String raw : List.of("{\"code\":\"1\",\"data\":[{\"totalEq\":\"100\"}]}",
                "{\"code\":\"0\",\"data\":[{\"totalEq\":\"100\"},{\"totalEq\":\"100\"}]}",
                "{\"code\":\"0\",\"data\":[{\"details\":[{\"ccy\":\"USDT\",\"availBal\":\"100\"}]}]}",
                "{\"code\":\"0\",\"data\":[{\"totalEq\":\"0\"}]}",
                "{\"code\":\"0\",\"data\":[{\"totalEq\":\"oops\"}]}")) {
            var service = new AccountSnapshotService(new FixedRestClient(new ObjectMapper().readTree(raw)));
            org.assertj.core.api.Assertions.assertThatThrownBy(service::verifiedFunds)
                    .hasMessage("ACCOUNT_EQUITY_UNAVAILABLE");
        }
    }

    @Test
    void labelsDemoBalanceAsDemoRatherThanLive() throws Exception {
        JsonNode response = new ObjectMapper().readTree(
                "{\"code\":\"0\",\"data\":[{\"totalEq\":\"100\",\"availEq\":\"80\"}]}");
        AccountSnapshotService service = new AccountSnapshotService(new FixedRestClient(response));
        service.configureTrading(new TradingProperties(TradingMode.DEMO, true, 120, false));

        assertThat(service.summary().mode()).isEqualTo("OKX_DEMO");
        assertThat(service.verifyOkx().ok()).isTrue();
    }

    @Test
    void logsParsedBalanceFieldsAndSourceWithoutRawResponse() throws Exception {
        JsonNode response = new ObjectMapper().readTree(
                "{\"code\":\"0\",\"data\":[{\"totalEq\":\"100\",\"availEq\":\"80\",\"details\":[{\"ccy\":\"USDT\",\"eq\":\"100\",\"availBal\":\"80\"}]}]}");
        Logger logger = (Logger) LoggerFactory.getLogger(AccountSnapshotService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            AccountSnapshotService service = new AccountSnapshotService(new FixedRestClient(response));

            assertThat(service.summary().availableBalance()).isEqualByComparingTo("80");

            List<String> messages = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertThat(messages).anyMatch(message -> message.contains("OKX account balance parsed")
                    && message.contains("availableSource=details.USDT.availBal")
                    && message.contains("equity=100")
                    && message.contains("availableBalance=80"));
            assertThat(messages).noneMatch(message -> message.contains("rawResponse=")
                    || message.contains("secret"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void logsEmptyAccountResponseAsDistinctDiagnostic() throws Exception {
        JsonNode response = new ObjectMapper().readTree("{\"code\":\"0\",\"data\":[]}");
        Logger logger = (Logger) LoggerFactory.getLogger(AccountSnapshotService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            new AccountSnapshotService(new FixedRestClient(response)).summary();

            assertThat(appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList())
                    .anyMatch(message -> message.contains("OKX account balance unavailable")
                            && message.contains("reason=EMPTY_RESPONSE"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void logsAccountApiFailureAsDistinctDiagnostic() {
        Logger logger = (Logger) LoggerFactory.getLogger(AccountSnapshotService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            new AccountSnapshotService(new FailingRestClient()).summary();

            assertThat(appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList())
                    .anyMatch(message -> message.contains("OKX account balance unavailable")
                            && message.contains("reason=API_ERROR"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void rejectsMalformedBalanceInsteadOfReportingSuccessfulZeroBalances() throws Exception {
        JsonNode response = new ObjectMapper().readTree("""
                {"code":"0","data":[{"totalEq":"invalid","availEq":"80"}]}
                """);
        AccountSnapshotService service = new AccountSnapshotService(new FixedRestClient(response));
        service.configureTrading(new TradingProperties(TradingMode.DEMO, true, 120, false));

        assertThat(service.summary().mode()).isEqualTo("OKX_ERROR");
        assertThat(service.verifyOkx().ok()).isFalse();
    }

    @Test
    void preservesExplicitZeroWithPositiveCashBalance() throws Exception {
        AccountSummary summary = summaryFor("""
                {"totalEq":"100","availEq":"0","details":[
                  {"ccy":"USDT","availEq":"0","availBal":"0","cashBal":"100","eq":"100"}
                ]}
                """);

        assertThat(summary.mode()).isEqualTo("OKX_REAL");
        assertThat(summary.equity()).isEqualByComparingTo("100");
        assertThat(summary.availableBalance()).isZero();
    }

    @Test
    void preservesUsdtAvailableEquityEvenWhenOtherAvailableAmountsArePositive() throws Exception {
        AccountSummary summary = summaryFor("""
                {"totalEq":"200","availEq":"150","details":[
                  {"ccy":"USDT","availEq":"0","availBal":"90","eq":"100"}
                ]}
                """);

        assertThat(summary.availableBalance()).isZero();
    }

    @Test
    void zeroAccountAvailableEquityBlocksPositiveUsdtAvailableBalance() throws Exception {
        AccountSummary summary = summaryFor("""
                {"totalEq":"200","availEq":"0","details":[{"ccy":"USDT","availBal":"90"}]}
                """);

        assertThat(summary.availableBalance()).isZero();
    }

    @Test
    void fallsBackOnlyToUsdtAvailableBalanceWhenItsAvailableEquityIsBlank() throws Exception {
        AccountSummary summary = summaryFor("""
                {"totalEq":"200","availEq":"150","details":[
                  {"ccy":"BTC","availEq":"2"}, {"ccy":"USDT","availEq":"","availBal":"18.50"}
                ]}
                """);

        assertThat(summary.availableBalance()).isEqualByComparingTo("18.50");
    }

    @Test
    void reportsUnavailableWhenOnlyAggregateAndCashAmountsArePresent() throws Exception {
        AccountSummary summary = summaryFor("""
                {"totalEq":"200","availEq":"150","details":[
                  {"ccy":"BTC","availEq":"2"}, {"ccy":"USDT","availEq":null,"cashBal":"90","eq":"100"}
                ]}
                """);

        assertThat(summary.mode()).isEqualTo("OKX_REAL");
        assertThat(summary.equity()).isEqualByComparingTo("200");
        assertThat(summary.availableBalance()).isNull();
    }

    @Test
    void rejectsMalformedUsdtAvailableEquityEvenWhenFallbackBalanceIsPositive() throws Exception {
        AccountSummary summary = summaryFor("""
                {"totalEq":"200","details":[{"ccy":"USDT","availEq":{},"availBal":"90"}]}
                """);

        assertThat(summary.mode()).isEqualTo("OKX_ERROR");
        assertThat(summary.availableBalance()).isNull();
    }

    private static AccountSummary summaryFor(String account) throws Exception {
        JsonNode response = new ObjectMapper().readTree("{\"code\":\"0\",\"data\":[" + account + "]}");
        return new AccountSnapshotService(new FixedRestClient(response)).summary();
    }

    private static final class FixedRestClient extends OkxRestClient {
        private final JsonNode response;

        private FixedRestClient(JsonNode response) {
            super(null, null, null, null);
            this.response = response;
        }

        @Override
        public JsonNode privateGet(String path) {
            assertThat(path).isEqualTo("/api/v5/account/balance");
            return response;
        }
    }

    private static final class FailingRestClient extends OkxRestClient {
        private FailingRestClient() {
            super(null, null, null, null);
        }

        @Override
        public JsonNode privateGet(String path) {
            throw new IllegalStateException("OKX code=50101, msg=invalid account");
        }

        @Override
        public boolean hasCredentials() {
            return true;
        }
    }
}
