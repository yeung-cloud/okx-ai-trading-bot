package com.example.quant.fund;

import java.util.Optional;
import org.springframework.data.repository.Repository;

interface FundJournalRepository extends Repository<FundJournalEntry, Long> {
    Optional<FundJournalEntry> findFirstByOwnerOrderByRevisionDesc(String owner);
    FundJournalEntry saveAndFlush(FundJournalEntry event);
}
