package com.example.quant.agent.journal;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;

/** Read-only review boundary. The implementation must also enforce the authenticated owner and local venue. */
public interface JournalReportSource {
    Map<Long, JsonNode> forEvents(List<Long> eventIds);
}
