package com.example.quant.controller;

import com.example.quant.auth.AdminOnly;
import com.example.quant.config.AccountRiskProperties;
import com.example.quant.risk.AccountRiskGuardService;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/quant/risk")
public class AccountRiskController {
    private final AccountRiskGuardService riskGuardService;
    private final AccountRiskProperties properties;

    public AccountRiskController(AccountRiskGuardService riskGuardService, AccountRiskProperties properties) {
        this.riskGuardService = riskGuardService;
        this.properties = properties;
    }

    @GetMapping("/kill-switch")
    public Map<String, Object> killSwitchStatus() {
        return Map.of(
                "active", riskGuardService.isKillSwitchActive(),
                "reason", riskGuardService.killSwitchReason(),
                "accountMaxGrossExposureUsdt", properties.accountMaxGrossExposureUsdt(),
                "maxSameDirectionPositions", properties.maxSameDirectionPositions(),
                "dailyLossAction", properties.dailyLossAction().name()
        );
    }

    @AdminOnly
    @PostMapping("/kill-switch")
    public Map<String, Object> toggleKillSwitch(
            @RequestParam boolean enabled,
            @RequestParam(required = false, defaultValue = "API_TRIGGERED") String reason
    ) {
        if (enabled) {
            riskGuardService.activateKillSwitch(reason);
        } else {
            riskGuardService.deactivateKillSwitch();
        }
        return killSwitchStatus();
    }
}
