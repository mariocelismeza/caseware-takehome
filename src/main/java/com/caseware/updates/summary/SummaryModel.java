package com.caseware.updates.summary;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Data contract of the summary pipeline: normalized diff records in, a structured summary out, and
 * the immutable evidence that ties the two together. Records are plain values so that every hash
 * can be recomputed from stored JSON at any later date.
 */
public final class SummaryModel {
    private SummaryModel() {}

    public enum Materiality { LOW, MEDIUM, HIGH }

    /**
     * One normalized change between two template versions. {@code id} is derived from
     * (op, path, before, after) only, so reclassifying a change does not change its identity.
     *
     * @param label human-readable name taken from the template itself (not generated)
     */
    public record ChangeRecord(
            String id, String op, String path, String category, Materiality materiality,
            String label, String before, String after) {

        public static String stableId(String op, String path, String before, String after) {
            Map<String, Object> identity = new TreeMap<>();
            identity.put("after", after);
            identity.put("before", before);
            identity.put("op", op);
            identity.put("path", path);
            return "ch_" + Canonical.sha256(Canonical.json(identity)).substring(0, 12);
        }

        Map<String, Object> canonical() {
            Map<String, Object> m = new TreeMap<>();
            m.put("after", after);
            m.put("before", before);
            m.put("category", category);
            m.put("id", id);
            m.put("label", label);
            m.put("materiality", materiality.name());
            m.put("op", op);
            m.put("path", path);
            return m;
        }
    }

    /**
     * Everything that determines a summary. Two requests with equal keys may share one stored summary
     * across all engagements and regions; anything that could change the text is in the key.
     *
     * <ul>
     *   <li>Content identity: {@code templateId, market, baseContentHash, targetContentHash} (version ids
     *       are display labels; hashes are what was compared).</li>
     *   <li>Rendering: {@code language}.</li>
     *   <li>Generation: {@code promptVersion, modelId}; validation: {@code policyVersion} (classifier
     *       rules, validator, review thresholds). A change to any of these produces a new key for future
     *       displays; summaries already shown are never mutated or regenerated.</li>
     * </ul>
     */
    public record SummaryKey(
            String templateId, String market, String baseVersionId, String baseContentHash,
            String targetVersionId, String targetContentHash, String language,
            String promptVersion, String modelId, String policyVersion) {

        /** Cache identity: excludes the version-id labels, includes everything that shapes the text. */
        public String cacheKey() {
            Map<String, Object> m = new TreeMap<>();
            m.put("baseContentHash", baseContentHash);
            m.put("language", language);
            m.put("market", market);
            m.put("modelId", modelId);
            m.put("policyVersion", policyVersion);
            m.put("promptVersion", promptVersion);
            m.put("targetContentHash", targetContentHash);
            m.put("templateId", templateId);
            return Canonical.sha256(Canonical.json(m));
        }

        Map<String, Object> canonical() {
            Map<String, Object> m = new TreeMap<>();
            m.put("baseContentHash", baseContentHash);
            m.put("baseVersionId", baseVersionId);
            m.put("language", language);
            m.put("market", market);
            m.put("modelId", modelId);
            m.put("policyVersion", policyVersion);
            m.put("promptVersion", promptVersion);
            m.put("targetContentHash", targetContentHash);
            m.put("targetVersionId", targetVersionId);
            m.put("templateId", templateId);
            return m;
        }
    }

    /** A sentence shown to the user, with the change ids it claims to describe. */
    public record Claim(String id, String text, Materiality materiality, List<String> changeIds) {
        Map<String, Object> canonical() {
            Map<String, Object> m = new TreeMap<>();
            m.put("changeIds", changeIds);
            m.put("id", id);
            m.put("materiality", materiality.name());
            m.put("text", text);
            return m;
        }
    }

    /** Structured model output after schema parsing (the raw model response is kept separately). */
    public record Summary(SummaryKey key, String headline, List<Claim> claims, int lowMaterialityChangeCount) {
        Map<String, Object> canonical() {
            Map<String, Object> m = new TreeMap<>();
            m.put("claims", claims.stream().map(Claim::canonical).toList());
            m.put("headline", headline);
            m.put("key", key.canonical());
            m.put("lowMaterialityChangeCount", lowMaterialityChangeCount);
            return m;
        }

        public String hash() {
            return Canonical.sha256(Canonical.json(canonical()));
        }
    }

    public static String diffHash(List<ChangeRecord> diff) {
        return Canonical.sha256(Canonical.json(diff.stream()
                .sorted(java.util.Comparator.comparing(ChangeRecord::path).thenComparing(ChangeRecord::op))
                .map(ChangeRecord::canonical).toList()));
    }

    /**
     * Write-once evidence for one summary (home region, S3 Object Lock). The per-user decision record
     * (in-region) points to {@code summaryHash}.
     *
     * @param semanticVerdicts claim id to verdict from the entailment check / reviewer (not deterministic)
     */
    public record EvidenceRecord(
            SummaryKey key, String cacheKey, String diffHash, String summaryHash, String diffToolVersion,
            String validatorVersion, List<String> deterministicChecksPassed, Map<String, String> semanticVerdicts,
            String reviewer, String rawModelResponseSha256, String generatedAt, String approvedAt) {}
}
