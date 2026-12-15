package com.example.quant.system;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingProperties;
import java.math.BigDecimal;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SystemControlServiceTest {

    @Test
    void anotherInstancesStopBlocksSubmissionAndSurvivesUnrelatedSaves() {
        var repo = mock(SystemControlRepository.class);
        var service = new SystemControlService(tradingProperties(), repo);
        var stored = new SystemControlEntity();
        stored.setEmergencyStop(true);
        when(repo.findById("GLOBAL")).thenReturn(Optional.of(stored));
        assertThat(service.emergencyStopAtSubmission()).isTrue();
        service.disableAutoTrade();
        assertThat(stored.isEmergencyStop()).isTrue();
        service.resume();
        assertThat(stored.isEmergencyStop()).isFalse();
        assertThat(service.emergencyStopAtSubmission()).isFalse();
    }

    @Test
    void persistsAutoTradeRuntimeStateAndRestoresItAfterRestart() {
        SystemControlRepository repository = mock(SystemControlRepository.class);
        when(repository.findById("GLOBAL")).thenReturn(Optional.empty());
        when(repository.save(any(SystemControlEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        SystemControlService service = new SystemControlService(tradingProperties(), repository);

        SystemControlService.SystemStatus enabled = AuthUserContext.callAs("alice", () ->
                service.enableAutoTrade(BigDecimal.valueOf(50), AutoTradeRiskMode.NO_RISK, 65, 3));

        ArgumentCaptor<SystemControlEntity> captor = ArgumentCaptor.forClass(SystemControlEntity.class);
        verify(repository).save(captor.capture());
        SystemControlEntity saved = captor.getValue();
        assertThat(enabled.autoTradeEnabled()).isTrue();
        assertThat(saved.isAutoTradeEnabled()).isTrue();
        assertThat(saved.getAutoTradeOwnerUsername()).isEqualTo("alice");
        assertThat(saved.getAutoTradeRiskMode()).isEqualTo("NO_RISK");
        assertThat(saved.getAutoTradeMarginUsdt()).isEqualByComparingTo("50");
        assertThat(saved.getNoRiskMinScore()).isEqualTo(65);
        assertThat(saved.getAutoTradeMinLeverage()).isEqualTo(3);

        SystemControlRepository restartedRepository = mock(SystemControlRepository.class);
        when(restartedRepository.findById("GLOBAL")).thenReturn(Optional.of(saved));
        SystemControlService restarted = new SystemControlService(tradingProperties(), restartedRepository);

        SystemControlService.SystemStatus restored = restarted.status();
        assertThat(restored.autoTradeEnabled()).isTrue();
        assertThat(restored.autoTradeOwnerUsername()).isEqualTo("alice");
        assertThat(restored.autoTradeRiskMode()).isEqualTo(AutoTradeRiskMode.NO_RISK);
        assertThat(restored.autoTradeMarginUsdt()).isEqualByComparingTo("50");
        assertThat(restored.noRiskMinScore()).isEqualTo(65);
        assertThat(restored.autoTradeMinLeverage()).isEqualTo(3);
    }

    @Test
    void persistsDisableAndEmergencyStopState() {
        SystemControlRepository repository = mock(SystemControlRepository.class);
        when(repository.findById("GLOBAL")).thenReturn(Optional.empty());
        when(repository.save(any(SystemControlEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        SystemControlService service = new SystemControlService(tradingProperties(), repository);

        service.enableAutoTrade(BigDecimal.valueOf(20), AutoTradeRiskMode.STRICT);
        service.disableAutoTrade();
        service.emergencyStop();

        ArgumentCaptor<SystemControlEntity> captor = ArgumentCaptor.forClass(SystemControlEntity.class);
        verify(repository, org.mockito.Mockito.atLeast(3)).save(captor.capture());
        SystemControlEntity saved = captor.getValue();
        assertThat(saved.isEmergencyStop()).isTrue();
        assertThat(saved.isAutoTradeEnabled()).isFalse();
    }

    @Test
    void defaultsAutoTradeRiskModeToStrict() {
        SystemControlService service = new SystemControlService(tradingProperties());

        SystemControlService.SystemStatus status = service.enableAutoTrade(BigDecimal.valueOf(50));

        assertThat(status.autoTradeRiskMode()).isEqualTo(AutoTradeRiskMode.STRICT);
    }

    @Test
    void enablesNoRiskModeWhenUserSelectsIt() {
        SystemControlService service = new SystemControlService(tradingProperties());

        SystemControlService.SystemStatus status = service.enableAutoTrade(BigDecimal.valueOf(50), AutoTradeRiskMode.NO_RISK);

        assertThat(status.autoTradeRiskMode()).isEqualTo(AutoTradeRiskMode.NO_RISK);
        assertThat(service.autoTradeRiskMode()).isEqualTo(AutoTradeRiskMode.NO_RISK);
    }

    @Test
    void calculatesAutoTradeBudgetFromLatestAvailableBalancePercentage() {
        SystemControlService service = new SystemControlService(tradingProperties());

        SystemControlService.SystemStatus status = service.enableAutoTradePercent(
                BigDecimal.valueOf(80), AutoTradeRiskMode.STRICT);

        assertThat(status.autoTradeBudgetMode()).isEqualTo(AutoTradeBudgetMode.AVAILABLE_BALANCE_PERCENT);
        assertThat(status.autoTradeMarginPct()).isEqualByComparingTo("80");
        assertThat(service.resolveAutoTradeTotalBudget(BigDecimal.valueOf(100)))
                .isEqualByComparingTo("80");
        assertThat(service.resolveAutoTradeTotalBudget(BigDecimal.valueOf(200)))
                .isEqualByComparingTo("160");
    }

    @Test
    void rejectsAvailableBalancePercentageOutsideOneToOneHundred() {
        SystemControlService service = new SystemControlService(tradingProperties());

        assertThatThrownBy(() -> service.enableAutoTradePercent(BigDecimal.ZERO, AutoTradeRiskMode.STRICT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("可用余额百分比必须在0到100之间");
        assertThatThrownBy(() -> service.enableAutoTradePercent(BigDecimal.valueOf(100.01), AutoTradeRiskMode.STRICT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("可用余额百分比必须在0到100之间");
    }

    @Test
    void persistsDynamicBudgetModeAndRestoresItAfterRestart() {
        SystemControlRepository repository = mock(SystemControlRepository.class);
        when(repository.findById("GLOBAL")).thenReturn(Optional.empty());
        when(repository.save(any(SystemControlEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        SystemControlService service = new SystemControlService(tradingProperties(), repository);

        service.enableAutoTradePercent(BigDecimal.valueOf(80), AutoTradeRiskMode.STRICT);

        ArgumentCaptor<SystemControlEntity> captor = ArgumentCaptor.forClass(SystemControlEntity.class);
        verify(repository).save(captor.capture());
        SystemControlEntity saved = captor.getValue();
        assertThat(saved.getAutoTradeBudgetMode()).isEqualTo("AVAILABLE_BALANCE_PERCENT");
        assertThat(saved.getAutoTradeMarginPct()).isEqualByComparingTo("80");

        SystemControlRepository restartedRepository = mock(SystemControlRepository.class);
        when(restartedRepository.findById("GLOBAL")).thenReturn(Optional.of(saved));
        SystemControlService restarted = new SystemControlService(tradingProperties(), restartedRepository);

        assertThat(restarted.status().autoTradeBudgetMode()).isEqualTo(AutoTradeBudgetMode.AVAILABLE_BALANCE_PERCENT);
        assertThat(restarted.status().autoTradeMarginPct()).isEqualByComparingTo("80");
        assertThat(restarted.resolveAutoTradeTotalBudget(BigDecimal.valueOf(200)))
                .isEqualByComparingTo("160");
    }

    @Test
    void storesUserSelectedNoRiskMinimumScore() {
        SystemControlService service = new SystemControlService(tradingProperties());

        SystemControlService.SystemStatus status = service.enableAutoTrade(
                BigDecimal.valueOf(50),
                AutoTradeRiskMode.NO_RISK,
                60
        );

        assertThat(status.noRiskMinScore()).isEqualTo(60);
        assertThat(service.noRiskMinScore()).isEqualTo(60);
    }

    @Test
    void storesUserSelectedAutoTradeMinimumLeverage() {
        SystemControlService service = new SystemControlService(tradingProperties());

        SystemControlService.SystemStatus status = service.enableAutoTrade(
                BigDecimal.valueOf(50),
                AutoTradeRiskMode.NO_RISK,
                69,
                5
        );

        assertThat(status.autoTradeMinLeverage()).isEqualTo(5);
        assertThat(service.autoTradeMinLeverage()).isEqualTo(5);
    }

    @Test
    void remembersUserWhoEnabledAutoTrade() {
        SystemControlService service = new SystemControlService(tradingProperties());

        SystemControlService.SystemStatus status = AuthUserContext.callAs("alice", () ->
                service.enableAutoTrade(BigDecimal.valueOf(50), AutoTradeRiskMode.NO_RISK, 65, 3));

        assertThat(status.autoTradeOwnerUsername()).isEqualTo("alice");
        assertThat(service.autoTradeOwnerUsername()).isEqualTo("alice");
    }

    @Test
    void rejectsNullRiskModeWhenExplicitlyProvided() {
        SystemControlService service = new SystemControlService(tradingProperties());

        assertThatThrownBy(() -> service.enableAutoTrade(BigDecimal.valueOf(50), null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("自动交易风险模式不能为空");
    }

    private static TradingProperties tradingProperties() {
        return new TradingProperties("SEMI_AUTO", true, true, 120, false);
    }

    @Test
    void staleSaveRetriesAgainstStoppedRowAndResumeFailureStaysStopped() {
        var repo = mock(SystemControlRepository.class);
        var service = new SystemControlService(tradingProperties(), repo);
        var stopped = new SystemControlEntity();
        stopped.setEmergencyStop(true);
        when(repo.findById("GLOBAL")).thenReturn(Optional.of(new SystemControlEntity()), Optional.of(stopped));
        var conflict = new org.springframework.dao.OptimisticLockingFailureException("stale");
        when(repo.save(any())).thenThrow(conflict).thenReturn(stopped).thenThrow(conflict);
        service.disableAutoTrade();
        assertThat(stopped.isEmergencyStop()).isTrue();
        assertThat(service.emergencyStopEnabled()).isTrue();
        assertThatThrownBy(service::resume).isSameAs(conflict);
        assertThat(service.emergencyStopAtSubmission()).isTrue();
    }

    @Test
    void resumingFromAStaleInstanceDoesNotRestoreItsFormerAutoTradeFlag() {
        var repo = mock(SystemControlRepository.class);
        var service = new SystemControlService(tradingProperties(), repo);
        service.enableAutoTrade(BigDecimal.TEN, AutoTradeRiskMode.STRICT);
        var stopped = new SystemControlEntity();
        stopped.setEmergencyStop(true);
        when(repo.findById("GLOBAL")).thenReturn(Optional.of(stopped));
        service.resume();
        assertThat(service.autoTradeEnabled()).isFalse();
        assertThat(stopped.isAutoTradeEnabled()).isFalse();
        assertThat(stopped.isEmergencyStop()).isFalse();
    }

    @Test
    void stopAndResumeOnPeerCannotReviveStaleScheduler() {
        var repo = mock(SystemControlRepository.class);
        var peer = new SystemControlService(tradingProperties(), repo);
        peer.enableAutoTrade(BigDecimal.TEN);
        var resumed = new SystemControlEntity();
        resumed.setAutoTradeEnabled(false);
        resumed.setEmergencyStop(false);
        when(repo.findById("GLOBAL")).thenReturn(Optional.of(resumed));
        assertThat(peer.autoTradeEnabled()).isFalse();
        peer.selectTradingOwner("alice");
        assertThat(resumed.isAutoTradeEnabled()).isFalse();
    }
}
