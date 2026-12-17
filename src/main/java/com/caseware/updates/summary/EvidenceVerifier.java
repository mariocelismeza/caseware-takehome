package com.caseware.updates.summary;

import com.caseware.updates.summary.SummaryModel.ChangeRecord;
import com.caseware.updates.summary.SummaryModel.Claim;
import com.caseware.updates.summary.SummaryModel.EvidenceRecord;
import com.caseware.updates.summary.SummaryModel.Materiality;
import com.caseware.updates.summary.SummaryModel.Summary;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Defending a summary months later without re-running the model: recompute the diff from the two
 * immutable template versions, check every stored hash, then list which source changes back each
 * sentence the user read. Also renders the deterministic fallback shown when no validated summary
 * exists.
 */
public final class EvidenceVerifier {

    public record Trace(String claimId, String claimText, List<String> sourceChanges) {}

    public record Verification(List<String> mismatches, List<Trace> traces) {
        public boolean intact() {
            return mismatches.isEmpty();
        }
    }

    /**
     * Checks integrity only: that the stored artefacts are byte-for-byte what was recorded and that
     * every cited change exists. It does not re-judge whether a sentence is a fair description of its
     * changes; that semantic verdict is the stored reviewer/entailment record.
     *
     * @param recomputedDiff diff re-extracted in November from the immutable base and target versions
     * @param storedSummary the summary as stored (and as displayed) in March
     * @param rawModelResponse the stored raw model response bytes
     */
    public Verification verify(EvidenceRecord evidence, List<ChangeRecord> recomputedDiff, Summary storedSummary,
            byte[] rawModelResponse) {
        List<String> mismatches = new ArrayList<>();
        if (!evidence.rawModelResponseSha256().equals(Canonical.sha256(rawModelResponse))) {
            mismatches.add("stored raw model response does not match the recorded hash");
        }
        if (!evidence.key().equals(storedSummary.key())) {
            mismatches.add("summary key differs from evidence key");
        }
        if (!evidence.cacheKey().equals(evidence.key().cacheKey())) {
            mismatches.add("cache key does not match its key dimensions");
        }
        if (!evidence.diffHash().equals(SummaryModel.diffHash(recomputedDiff))) {
            mismatches.add("recomputed diff hash differs: templates or diff tool changed");
        }
        if (!evidence.summaryHash().equals(storedSummary.hash())) {
            mismatches.add("stored summary does not match the hash recorded when it was shown");
        }
        Map<String, ChangeRecord> byId = recomputedDiff.stream()
                .collect(Collectors.toMap(ChangeRecord::id, Function.identity()));
        List<Trace> traces = new ArrayList<>();
        for (Claim c : storedSummary.claims()) {
            for (String id : c.changeIds()) {
                if (!byId.containsKey(id)) {
                    mismatches.add("claim " + c.id() + " cites " + id + ", which is not in the recomputed diff");
                }
            }
            traces.add(new Trace(c.id(), c.text(), c.changeIds().stream()
                    .map(id -> byId.containsKey(id) ? describe(byId.get(id)) : id + " (MISSING)")
                    .toList()));
        }
        return new Verification(mismatches, traces);
    }

    /** Deterministic, model-free rendering of a diff, used until a validated summary exists. */
    public static List<String> fallback(List<ChangeRecord> diff) {
        List<String> lines = new ArrayList<>();
        diff.stream()
                .filter(c -> c.materiality() != Materiality.LOW)
                .sorted(Comparator.comparing(ChangeRecord::materiality).reversed().thenComparing(ChangeRecord::path))
                .forEach(c -> lines.add("[" + c.materiality() + "] " + switch (c.op()) {
                    case "add" -> "Added " + c.label();
                    case "remove" -> "Removed " + c.label();
                    default -> "Changed " + c.label() + ": " + c.before() + " -> " + c.after();
                }));
        long low = diff.stream().filter(c -> c.materiality() == Materiality.LOW).count();
        if (low > 0) {
            lines.add("+ " + low + " minor change(s)");
        }
        return lines;
    }

    private static String describe(ChangeRecord r) {
        return r.id() + " " + r.op() + " " + r.path() + " [" + r.before() + " -> " + r.after() + "]";
    }
}
