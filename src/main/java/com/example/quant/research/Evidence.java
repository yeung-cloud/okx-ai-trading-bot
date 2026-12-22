package com.example.quant.research;

import java.time.Instant;

/** Only values with status OK may support a model conclusion. */
record Evidence(String id, String field, String value, String status, String source,
                Instant observedAt, Instant availableAt) {
    boolean usable() { return "OK".equals(status); }

    static Evidence missing(String id, String field) {
        return new Evidence(id, field, null, "MISSING", null, null, null);
    }
}
