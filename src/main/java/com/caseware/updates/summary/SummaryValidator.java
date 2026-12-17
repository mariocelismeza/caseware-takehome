package com.caseware.updates.summary;

import com.caseware.updates.summary.SummaryModel.ChangeRecord;
import com.caseware.updates.summary.SummaryModel.Claim;
import com.caseware.updates.summary.SummaryModel.Materiality;
import com.caseware.updates.summary.SummaryModel.Summary;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Deterministic gate between model output and users. It proves <em>structure and grounding</em>:
 * every claim cites real changes, required changes are covered, and numbers and identifiers in the
 * text exist in the cited changes. It cannot prove <em>meaning</em> ("lowers" vs "raises", invented
 * scope). Passing it is necessary, not sufficient: claims citing HIGH-materiality changes still need
 * the entailment check and human review defined by {@link #semanticGate(Summary, List)}.
 */
public final class SummaryValidator {

    public static final String VERSION = "summary-policy-2026.03";

    public enum Check {
        DIFF_INTEGRITY, STABLE_CHANGE_IDS, CITATIONS_RESOLVE, COVERAGE_HIGH_AND_MEDIUM,
        MATERIALITY_CONSISTENT, NUMBERS_GROUNDED, IDENTIFIERS_GROUNDED, NO_ADVICE_OR_CLIENT_CLAIMS,
        LOW_COUNT_MATCHES
    }

    /** What must still happen after the deterministic checks pass. */
    public enum SemanticGate { ENTAILMENT_CHECK_ONLY, ENTAILMENT_CHECK_AND_HUMAN_REVIEW }

    public record Report(Map<Check, List<String>> failures, SemanticGate semanticGate) {
        public boolean deterministicPassed() {
            return failures.values().stream().allMatch(List::isEmpty);
        }

        public List<Check> failedChecks() {
            return failures.entrySet().stream().filter(e -> !e.getValue().isEmpty()).map(Map.Entry::getKey).toList();
        }
    }

    private static final Pattern NUMBER = Pattern.compile("\\d+(?:\\.\\d+)?");
    private static final Pattern IDENTIFIER = Pattern.compile("\\b[A-Z]{1,4}-\\d+\\b");
    private static final List<String> FORBIDDEN = List.of(
            "your engagement", "your client", "you should", "you must", "we recommend", "compliant", "guarantee");

    public Report validate(List<ChangeRecord> diff, String expectedDiffHash, Summary s) {
        Map<Check, List<String>> f = new LinkedHashMap<>();
        for (Check c : Check.values()) {
            f.put(c, new ArrayList<>());
        }
        if (!SummaryModel.diffHash(diff).equals(expectedDiffHash)) {
            f.get(Check.DIFF_INTEGRITY).add("diff does not match the hash bound to this summary");
        }
        for (ChangeRecord c : diff) {
            if (!c.id().equals(ChangeRecord.stableId(c.op(), c.path(), c.before(), c.after()))) {
                f.get(Check.STABLE_CHANGE_IDS).add(c.id() + " is not derived from its content");
            }
        }
        Map<String, ChangeRecord> byId = diff.stream().collect(Collectors.toMap(ChangeRecord::id, Function.identity()));
        Set<String> cited = new HashSet<>();
        for (Claim claim : s.claims()) {
            List<ChangeRecord> refs = new ArrayList<>();
            if (claim.changeIds().isEmpty()) {
                f.get(Check.CITATIONS_RESOLVE).add(claim.id() + " cites nothing");
            }
            for (String id : claim.changeIds()) {
                ChangeRecord r = byId.get(id);
                if (r == null) {
                    f.get(Check.CITATIONS_RESOLVE).add(claim.id() + " cites unknown change " + id);
                } else {
                    refs.add(r);
                    cited.add(id);
                }
            }
            if (refs.isEmpty()) {
                continue;
            }
            Materiality highest = refs.stream().map(ChangeRecord::materiality).max(Enum::compareTo).orElseThrow();
            if (claim.materiality() != highest) {
                f.get(Check.MATERIALITY_CONSISTENT).add(claim.id() + " says " + claim.materiality()
                        + " but cites " + highest);
            }
            String evidence = refs.stream().map(r -> String.join(" ", nz(r.path()), nz(r.label()),
                    nz(r.before()), nz(r.after()))).collect(Collectors.joining(" "));
            Set<BigDecimal> groundedNumbers = numbers(evidence);
            Matcher n = NUMBER.matcher(claim.text());
            while (n.find()) {
                if (!groundedNumbers.contains(new BigDecimal(n.group()).stripTrailingZeros())) {
                    f.get(Check.NUMBERS_GROUNDED).add(claim.id() + ": '" + n.group() + "' not in cited changes");
                }
            }
            Matcher id = IDENTIFIER.matcher(claim.text());
            while (id.find()) {
                if (!evidence.contains(id.group())) {
                    f.get(Check.IDENTIFIERS_GROUNDED).add(claim.id() + ": '" + id.group() + "' not in cited changes");
                }
            }
            String lower = claim.text().toLowerCase(Locale.ROOT);
            for (String phrase : FORBIDDEN) {
                if (lower.contains(phrase)) {
                    f.get(Check.NO_ADVICE_OR_CLIENT_CLAIMS).add(claim.id() + ": '" + phrase + "'");
                }
            }
        }
        long uncitedLow = 0;
        for (ChangeRecord c : diff) {
            boolean isCited = cited.contains(c.id());
            if (c.materiality() != Materiality.LOW && !isCited) {
                f.get(Check.COVERAGE_HIGH_AND_MEDIUM).add(c.materiality() + " change " + c.id() + " not covered");
            }
            if (c.materiality() == Materiality.LOW && !isCited) {
                uncitedLow++;
            }
        }
        if (uncitedLow != s.lowMaterialityChangeCount()) {
            f.get(Check.LOW_COUNT_MATCHES).add("states " + s.lowMaterialityChangeCount() + ", diff has " + uncitedLow);
        }
        return new Report(f, semanticGate(s, diff));
    }

    /** Policy: any claim touching a HIGH-materiality change needs a human reviewer before display. */
    public SemanticGate semanticGate(Summary s, List<ChangeRecord> diff) {
        Set<String> high = diff.stream().filter(c -> c.materiality() == Materiality.HIGH)
                .map(ChangeRecord::id).collect(Collectors.toSet());
        boolean touchesHigh = s.claims().stream().flatMap(c -> c.changeIds().stream()).anyMatch(high::contains);
        return touchesHigh ? SemanticGate.ENTAILMENT_CHECK_AND_HUMAN_REVIEW : SemanticGate.ENTAILMENT_CHECK_ONLY;
    }

    /** Numbers in the cited text, plus their percentage form (0.045 also grounds "4.5"). */
    private static Set<BigDecimal> numbers(String text) {
        Set<BigDecimal> out = new HashSet<>();
        Matcher m = NUMBER.matcher(text);
        while (m.find()) {
            BigDecimal v = new BigDecimal(m.group());
            out.add(v.stripTrailingZeros());
            out.add(v.movePointRight(2).stripTrailingZeros());
        }
        return out;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
