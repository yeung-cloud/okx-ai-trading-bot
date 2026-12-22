package com.example.quant.account;

import com.example.quant.account.dto.OkxAccountBindRequest;
import com.example.quant.account.dto.OkxAccountBindingStatus;
import com.example.quant.agent.platform.SingleSymbolAccountLock;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingProperties;
import com.example.quant.config.TradingMode;
import java.util.Objects;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.context.ApplicationEventPublisher;

@Service
public class OkxAccountBindingService {
    private final TradingMode tradingMode;
    private final OkxCredentialStore credentialStore;
    private final OkxCredentialCodec credentialCodec;
    private ApplicationEventPublisher eventPublisher;
    private final SingleSymbolAccountLock accountLock;
    private final BindingExposureGuard exposureGuard;

    public OkxAccountBindingService(TradingProperties tradingProperties, OkxCredentialStore credentialStore,
                                    OkxCredentialCodec credentialCodec) {
        this(tradingProperties, credentialStore, credentialCodec, null, null);
    }

    @Autowired
    public OkxAccountBindingService(TradingProperties tradingProperties, OkxCredentialStore credentialStore,
                                    OkxCredentialCodec credentialCodec, SingleSymbolAccountLock accountLock,
                                    BindingExposureGuard exposureGuard) {
        this.tradingMode = tradingProperties.mode();
        this.credentialStore = credentialStore;
        this.credentialCodec = credentialCodec;
        this.accountLock = accountLock;
        this.exposureGuard = exposureGuard;
    }

    public OkxAccountBindingStatus bind(OkxAccountBindRequest request) {
        validate(request);
        return withBindingLock(() -> bindLocked(request));
    }

    private OkxAccountBindingStatus bindLocked(OkxAccountBindRequest request) {
        String owner = currentUsername();
        String apiKey = request.apiKey().trim();
        if (tradingMode.writesEnabled()) {
            if (accountLock == null || exposureGuard == null)
                throw new IllegalStateException("账户交易状态无法核实，绑定未变更");
            exposureGuard.requireSafeChange(owner, tradingMode, apiKey);
        }
        credentialStore.saveActive(owner, new StoredOkxCredential(
                credentialCodec.encode(apiKey),
                credentialCodec.encode(request.secret().trim()),
                credentialCodec.encode(request.passphrase().trim()),
                mask(apiKey)
        ));
        if (eventPublisher != null) {
            eventPublisher.publishEvent(new OkxAccountBoundEvent(owner));
        }
        return status();
    }

    @Autowired(required = false)
    void configureEventPublisher(ApplicationEventPublisher eventPublisher) {
        this.eventPublisher = eventPublisher;
    }

    public OkxAccountBindingStatus status() {
        return credentialStore.findActive(currentUsername())
                .map(value -> new OkxAccountBindingStatus(true, value.maskedApiKey(), tradingMode))
                .orElseGet(() -> OkxAccountBindingStatus.unbound(tradingMode));
    }

    public OkxAccountBindingStatus unbind() {
        return withBindingLock(() -> {
            credentialStore.deleteActive(currentUsername());
            if (eventPublisher != null) eventPublisher.publishEvent(new OkxAccountUnboundEvent(currentUsername()));
            return status();
        });
    }

    private OkxAccountBindingStatus withBindingLock(java.util.function.Supplier<OkxAccountBindingStatus> change) {
        if (accountLock == null) return change.get(); // standalone in-memory clients
        var result = accountLock.run(currentUsername(), change);
        if (result == null) throw new IllegalStateException("账户正在执行交易或对账，绑定未变更，请稍后重试");
        return result;
    }

    /** A reconnect can race revocation. A read must never replace the current binding.
     * Legacy credentials remain readable and are re-encoded on explicit rebind only. */
    @org.springframework.transaction.annotation.Transactional(readOnly = true,
            propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public Optional<OkxCredentials> credentials() {
        return readOnlyCredentials();
    }

    @org.springframework.transaction.annotation.Transactional(readOnly = true,
            propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public Optional<OkxCredentials> readOnlyCredentials() {
        return credentialStore.findActive(currentUsername()).map(this::decode);
    }

    private OkxCredentials decode(StoredOkxCredential value) {
        return new OkxCredentials(
                credentialCodec.decode(value.encodedApiKey()),
                credentialCodec.decode(value.encodedSecret()),
                credentialCodec.decode(value.encodedPassphrase())
        );
    }

    private static void validate(OkxAccountBindRequest request) {
        Objects.requireNonNull(request, "绑定请求不能为空");
        requireText(request.apiKey(), "API Key不能为空");
        requireText(request.secret(), "Secret不能为空");
        requireText(request.passphrase(), "Passphrase不能为空");
    }

    private static void requireText(String value, String message) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(message);
        }
    }

    private static String mask(String apiKey) {
        if (apiKey.length() <= 8) {
            return "****";
        }
        return apiKey.substring(0, 4) + "****" + apiKey.substring(apiKey.length() - 4);
    }

    private static String currentUsername() {
        return AuthUserContext.currentUsername().orElse(OkxCredentialStore.SYSTEM_USER);
    }

    public record OkxCredentials(String apiKey, String secret, String passphrase) {
        @Override public String toString() { return "OkxCredentials[redacted]"; }
    }
}
