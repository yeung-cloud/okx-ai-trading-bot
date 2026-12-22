package com.example.quant.research;

import com.example.quant.research.ResearchInputs.Mapping;
import com.example.quant.research.ResearchInputs.Observation;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static com.example.quant.research.ResearchInputs.validSource;
import static com.example.quant.research.ResearchInputs.visible;

/** Contract identity must be explicit. Public data and operator snapshots have identical timing checks. */
record ChainCheck(String status, String chain, String address, List<Evidence> fields,
                  Evidence mapping, List<Evidence> observations) {
    private static final List<String> FIELDS = List.of("contractPermissions", "top10Pct", "developerActivity");
    private static final Set<String> PERMISSIONS = Set.of("MINTABLE", "PAUSABLE", "BLACKLIST", "UPGRADEABLE",
            "OWNER_CONTROLLED", "RENOUNCED", "TIMELOCK", "MULTISIG");
    private static final Set<String> ACTIVITY = Set.of("TRANSFER", "EXCHANGE_TRANSFER", "SALE", "MINT",
            "BURN", "LIQUIDITY_REMOVED", "LIQUIDITY_ADDED", "NO_CHANGE");

    static ChainCheck assess(String symbol, Instant at, List<Mapping> mappings, List<Observation> data) {
        var candidates = mappings.stream().filter(m -> symbol.equals(m.symbol()) && validSource(m.source())
                && visible(m.observedAt(), m.availableAt(), at) && validMapping(m))
                .sorted(Comparator.comparing(Mapping::observedAt).reversed()).toList();
        if (candidates.isEmpty()) return unavailable("MISSING", null);
        var active = candidates.stream().filter(m -> m.expiresAt() == null || m.expiresAt().isAfter(at)).toList();
        if (active.isEmpty()) return unavailable("STALE", candidates.get(0));
        Mapping map = active.get(0);
        if (active.stream().anyMatch(m -> !m.chain().equals(map.chain()) || !m.kind().equals(map.kind())
                || "CONTRACT".equals(m.kind()) && !m.address().equalsIgnoreCase(map.address()))) {
            var conflict = unavailable("CONFLICT", null);
            return new ChainCheck("CONFLICT", null, null, conflict.fields(), conflict.mapping(),
                    active.stream().limit(24).map(m -> identity(m, "CONFLICT")).toList());
        }
        if ("NATIVE".equals(map.kind())) return unavailable("NOT_APPLICABLE", map);
        var fields = new ArrayList<Evidence>();
        var observations = new ArrayList<Evidence>();
        for (String field : FIELDS) fields.add(resolve(map, field, data, at, observations));
        String status = fields.stream().anyMatch(f -> "CONFLICT".equals(f.status())) ? "CONFLICT"
                : fields.stream().allMatch(Evidence::usable) ? "OK"
                : fields.stream().anyMatch(Evidence::usable) ? "PARTIAL"
                : fields.stream().anyMatch(f -> "STALE".equals(f.status())) ? "STALE" : "MISSING";
        return new ChainCheck(status, map.chain(), map.address().toLowerCase(Locale.ROOT),
                List.copyOf(fields), identity(map, "OK"), List.copyOf(observations));
    }

    private static boolean validMapping(Mapping map) {
        if (map.chain() == null || !map.chain().matches("[a-z0-9_-]{1,32}")) return false;
        if ("NATIVE".equals(map.kind())) return map.address() == null || map.address().isEmpty();
        return "CONTRACT".equals(map.kind()) && validAddress(map.address());
    }

    static boolean validAddress(String address) {
        return address != null && address.matches("0x[0-9a-fA-F]{40}") && !address.matches("0x0{40}");
    }

    private static Evidence identity(Mapping map, String status) {
        return new Evidence("C0", "contractMapping", map == null || !"OK".equals(status) ? null : map.address(),
                status, map == null ? null : map.source(), map == null ? null : map.observedAt(),
                map == null ? null : map.availableAt());
    }

    private static ChainCheck unavailable(String status, Mapping map) {
        return new ChainCheck(status, map == null ? null : map.chain(), null, FIELDS.stream().map(field ->
                new Evidence(id(field), field, null, status, map == null ? null : map.source(),
                        map == null ? null : map.observedAt(), map == null ? null : map.availableAt())).toList(),
                identity(map, status), List.of());
    }

    private static String id(String field) { return "C" + (FIELDS.indexOf(field) + 1); }

    private static Evidence resolve(Mapping map, String field, List<Observation> data, Instant at, List<Evidence> trail) {
        var rows = data.stream().filter(o -> map.chain().equals(o.chain()) && map.address().equalsIgnoreCase(o.address())
                && field.equals(o.field()) && validSource(o.source()) && visible(o.observedAt(), o.availableAt(), at)
                && normalize(field, o.value()) != null)
                .sorted(Comparator.comparing(Observation::observedAt).thenComparing(Observation::availableAt).reversed())
                .toList();
        if (rows.isEmpty()) return Evidence.missing(id(field), field);
        var latest = new java.util.HashMap<String, Instant>();
        var fresh = new ArrayList<Evidence>();
        long ttl = "top10Pct".equals(field) ? 3600 : 86400;
        for (var o : rows) {
            Instant last = latest.putIfAbsent(o.source(), o.observedAt());
            if (last != null && last.isAfter(o.observedAt())) continue;
            boolean stale = o.observedAt().isBefore(at.minusSeconds(ttl))
                    || o.expiresAt() != null && !o.expiresAt().isAfter(at);
            var observation = new Evidence(id(field), field, stale ? null : normalize(field, o.value()),
                    stale ? "STALE" : "OK", o.source(), o.observedAt(), o.availableAt());
            if (!stale) fresh.add(observation);
            if (trail.size() < 24) trail.add(observation);
        }
        var newest = rows.get(0);
        if (fresh.isEmpty()) return new Evidence(id(field), field, null, "STALE",
                newest.source(), newest.observedAt(), newest.availableAt());
        if (fresh.stream().map(Evidence::value).distinct().count() > 1) {
            var first = fresh.get(0);
            return new Evidence(id(field), field, null, "CONFLICT", first.source(), first.observedAt(), first.availableAt());
        }
        return fresh.get(0);
    }

    private static String normalize(String field, String raw) {
        if (raw == null) return null;
        return switch (field) {
            case "contractPermissions" -> PERMISSIONS.contains(raw) ? raw : null;
            case "developerActivity" -> ACTIVITY.contains(raw) ? raw : null;
            case "top10Pct" -> {
                if (!raw.matches("[0-9]{1,3}(?:\\.[0-9]{1,12})?")) yield null;
                var value = new BigDecimal(raw);
                yield value.compareTo(BigDecimal.valueOf(100)) <= 0 ? value.stripTrailingZeros().toPlainString() : null;
            }
            default -> null;
        };
    }
}
