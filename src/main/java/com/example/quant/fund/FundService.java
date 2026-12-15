package com.example.quant.fund;

import com.example.quant.auth.AuthUserContext;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** One independent research fund per authenticated owner. No exchange or model dependencies. */
@Service
public class FundService {
    private final FundJournalRepository journal;
    private final ObjectMapper mapper;

    FundService(FundJournalRepository journal, ObjectMapper mapper) {
        this.journal = journal;
        this.mapper = mapper;
    }

    record Snapshot(long revision, FundConfig config, FundRisk.State state, FundRisk.Snapshot account,
                    FundRisk.Entry entry, BigDecimal projectedLoss) {}
    record Status(long version, long revision, String mode, boolean ordersEnabled, String exam,
                  String brake, boolean reviewRequested) {}

    @Transactional(readOnly = true)
    public FundConfig config() {
        return latest(owner()).config;
    }

    @Transactional(readOnly = true)
    public Status status() {
        return status(latest(owner()));
    }

    @Transactional
    public FundConfig save(FundConfig requested) {
        String owner = owner();
        Snapshot prior = latest(owner);
        if (requested.version() != prior.config.version()) throw new StaleRevision();
        // Never reset the high-water mark or carry a pending review across a settings edit.
        FundRisk.State state = prior.state.reviewRequested() ? prior.state.lock(prior.state.brake()) : prior.state;
        return append(owner, prior, "CONFIG_SAVED", requested.nextVersion(), state, null, null, null).config;
    }

    @Transactional
    public Status requestReview(long revision) {
        String owner = owner();
        Snapshot prior = latest(owner);
        if (revision != prior.revision) throw new StaleRevision();
        return status(append(owner, prior, "REVIEW_REQUESTED", prior.config, prior.state.requestReview(), null, null, null));
    }

    /** Internal integration point only. No HTTP input can assert an account snapshot, exam pass or fill. */
    @Transactional
    FundRisk.Decision assess(FundRisk.Snapshot account, FundRisk.Entry entry) {
        String owner = owner();
        Snapshot prior = latest(owner);
        FundRisk.Decision decision = FundRisk.assess(prior.config, prior.state, account, entry, Instant.now());
        append(owner, prior, decision.reason(), prior.config, decision.state(), account, entry, decision.projectedLoss());
        return decision;
    }

    private static String owner() {
        return AuthUserContext.currentUsername().orElseThrow(() -> new SecurityException("请先登录"));
    }

    private static Status status(Snapshot s) {
        return new Status(s.config.version(), s.revision, "RESEARCH_ONLY", false, "UNVERIFIED",
                s.state.brake(), s.state.reviewRequested());
    }

    private Snapshot latest(String owner) {
        return journal.findFirstByOwnerOrderByRevisionDesc(owner).map(event -> {
            if (!owner.equals(event.owner())) throw new SecurityException("当前用户与基金所有人不匹配");
            try {
                Snapshot row = mapper.readValue(event.snapshot(), Snapshot.class);
                if (row == null || row.revision != event.revision() || row.config == null || row.state == null)
                    throw new IllegalStateException("基金记录不完整，禁止继续");
                return row;
            } catch (JsonProcessingException ex) {
                throw new IllegalStateException("基金记录无法读取，禁止继续", ex);
            }
        }).orElseGet(() -> new Snapshot(0, FundConfig.defaults(), FundRisk.State.initial(), null, null, null));
    }

    private Snapshot append(String owner, Snapshot prior, String kind, FundConfig config, FundRisk.State state,
                            FundRisk.Snapshot account, FundRisk.Entry entry, BigDecimal loss) {
        Snapshot next = new Snapshot(Math.incrementExact(prior.revision), config, state, account, entry, loss);
        try {
            // One append commits state and audit evidence together. The unique key rejects concurrent writers.
            journal.saveAndFlush(new FundJournalEntry(owner, next.revision, kind,
                    mapper.writeValueAsString(next), Instant.now()));
            return next;
        } catch (DataIntegrityViolationException conflict) {
            throw new StaleRevision();
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("基金记录无法写入，禁止继续", ex);
        }
    }

    static final class StaleRevision extends RuntimeException {
        StaleRevision() { super("基金配置或状态已更新，请刷新后重试"); }
    }
}
