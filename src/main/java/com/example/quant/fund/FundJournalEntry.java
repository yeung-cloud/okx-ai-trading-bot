package com.example.quant.fund;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;

@Entity
@Table(name = "quant_fund_research_journal",
        uniqueConstraints = @UniqueConstraint(name = "uq_fund_owner_revision", columnNames = {"user_name", "revision"}))
class FundJournalEntry {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(name = "user_name", nullable = false, length = 128, updatable = false)
    private String owner;
    @Column(nullable = false, updatable = false)
    private long revision;
    @Column(name = "event_kind", nullable = false, length = 48, updatable = false)
    private String eventKind;
    @Column(name = "snapshot_json", nullable = false, columnDefinition = "TEXT", updatable = false)
    private String snapshot;
    @Column(name = "recorded_at", nullable = false, updatable = false)
    private Instant recordedAt;

    protected FundJournalEntry() {}

    FundJournalEntry(String owner, long revision, String eventKind, String snapshot, Instant recordedAt) {
        this.owner = owner;
        this.revision = revision;
        this.eventKind = eventKind;
        this.snapshot = snapshot;
        this.recordedAt = recordedAt;
    }

    String owner() { return owner; }
    long revision() { return revision; }
    String snapshot() { return snapshot; }
}
