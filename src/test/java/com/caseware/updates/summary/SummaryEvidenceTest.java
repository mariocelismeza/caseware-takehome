package com.caseware.updates.summary;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.caseware.updates.summary.EvidenceVerifier.Verification;
import com.caseware.updates.summary.SummaryModel.ChangeRecord;
import com.caseware.updates.summary.SummaryModel.Claim;
import com.caseware.updates.summary.SummaryModel.EvidenceRecord;
import com.caseware.updates.summary.SummaryModel.Summary;
import com.caseware.updates.summary.SummaryModel.SummaryKey;
import com.caseware.updates.summary.SummaryValidator.Check;
import com.caseware.updates.summary.SummaryValidator.Report;
import com.caseware.updates.summary.SummaryValidator.SemanticGate;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Executable demonstration of the summary workflow on representative fixtures
 * ({@code src/test/resources/summary}): validation, fallback, cache identity, and defending in
 * November exactly what a user saw in March, without regenerating anything.
 */
class SummaryEvidenceTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final SummaryValidator validator = new SummaryValidator();

    private static <T> T load(String name, TypeReference<T> type) throws IOException {
        try (InputStream in = SummaryEvidenceTest.class.getResourceAsStream("/summary/" + name)) {
            return JSON.readValue(in, type);
        }
    }

    private static List<ChangeRecord> diff() throws IOException {
        return load("diff-2026.09-to-2026.12.json", new TypeReference<>() {});
    }

    private static Summary summary(String name) throws IOException {
        return load(name, new TypeReference<>() {});
    }

    private static EvidenceRecord evidence() throws IOException {
        return load("evidence-2026-03.json", new TypeReference<>() {});
    }

    private static byte[] rawResponse() throws IOException {
        try (InputStream in = SummaryEvidenceTest.class.getResourceAsStream("/summary/model-response-raw.json")) {
            return in.readAllBytes();
        }
    }

    @Test
    @DisplayName("valid summary passes every deterministic check, and still requires semantic review")
    void validSummary() throws IOException {
        Report r = validator.validate(diff(), evidence().diffHash(), summary("summary-valid.json"));
        assertTrue(r.deterministicPassed(), r.failures().toString());
        assertEquals(SemanticGate.ENTAILMENT_CHECK_AND_HUMAN_REVIEW, r.semanticGate(),
                "cites HIGH-materiality changes: a reviewer must approve before it replaces the fallback");
    }

    @Test
    @DisplayName("unsupported summary is rejected, with the specific reason per check")
    void invalidSummary() throws IOException {
        Report r = validator.validate(diff(), evidence().diffHash(), summary("summary-invalid.json"));
        assertFalse(r.deterministicPassed());
        assertEquals(List.of(Check.CITATIONS_RESOLVE, Check.COVERAGE_HIGH_AND_MEDIUM, Check.MATERIALITY_CONSISTENT,
                Check.NUMBERS_GROUNDED, Check.IDENTIFIERS_GROUNDED, Check.NO_ADVICE_OR_CLIENT_CLAIMS,
                Check.LOW_COUNT_MATCHES), r.failedChecks());
        assertTrue(r.failures().get(Check.IDENTIFIERS_GROUNDED).get(0).contains("P-15"));
        assertTrue(r.failures().get(Check.CITATIONS_RESOLVE).get(0).contains("ch_000000000000"));
    }

    @Test
    @DisplayName("limit of deterministic checks: a summary with the wrong meaning passes them")
    void deterministicChecksCannotDetectWrongMeaning() throws IOException {
        // "Raises ... from 5% to 4.5% ... for listed entities only": direction and scope are wrong,
        // yet every id, number and identifier is grounded. Only entailment + review can catch this.
        Report r = validator.validate(diff(), evidence().diffHash(), summary("summary-plausible-but-wrong.json"));
        assertTrue(r.deterministicPassed());
        assertEquals(SemanticGate.ENTAILMENT_CHECK_AND_HUMAN_REVIEW, r.semanticGate());
    }

    @Test
    @DisplayName("a tampered or re-extracted diff is detected before validation means anything")
    void diffIntegrity() throws IOException {
        List<ChangeRecord> d = new ArrayList<>(diff());
        ChangeRecord f = d.get(1);
        d.set(1, new ChangeRecord(f.id(), f.op(), f.path(), f.category(), f.materiality(), f.label(),
                f.before(), "0.04*PBT"));
        Report r = validator.validate(d, evidence().diffHash(), summary("summary-valid.json"));
        assertTrue(r.failedChecks().containsAll(List.of(Check.DIFF_INTEGRITY, Check.STABLE_CHANGE_IDS)));
    }

    @Test
    @DisplayName("deterministic fallback: shown at publish time and whenever a summary fails validation")
    void fallback() throws IOException {
        assertEquals(List.of(
                "[HIGH] Changed overall materiality formula: 0.05*PBT -> 0.045*PBT",
                "[HIGH] Added Required procedure P-14: test revenue cut-off, last 5 days",
                "[MEDIUM] Added Planning question Q-7: has the entity changed its revenue recognition policy?",
                "+ 1 minor change(s)"), EvidenceVerifier.fallback(diff()));
    }

    @Test
    @DisplayName("November review: every hash recomputes and each sentence traces to its source change")
    void defendMarchSummaryInNovember() throws Exception {
        Verification v = new EvidenceVerifier().verify(evidence(), diff(), summary("summary-valid.json"), rawResponse());
        assertTrue(v.intact(), v.mismatches().toString());
        assertEquals("k2", v.traces().get(1).claimId());
        assertEquals(List.of("ch_8f8a21f2fc81 replace /sections/materiality/formulas/overall [0.05*PBT -> 0.045*PBT]"),
                v.traces().get(1).sourceChanges());
    }

    @Test
    @DisplayName("an edited summary text no longer matches what the evidence says was shown")
    void tamperedSummaryDetected() throws IOException {
        Summary s = summary("summary-valid.json");
        List<Claim> claims = new ArrayList<>(s.claims());
        Claim c = claims.get(1);
        claims.set(1, new Claim(c.id(), c.text().replace("4.5%", "4%"), c.materiality(), c.changeIds()));
        Verification v = new EvidenceVerifier().verify(evidence(),
                diff(), new Summary(s.key(), s.headline(), claims, s.lowMaterialityChangeCount()), rawResponse());
        assertFalse(v.intact());
    }

    @Test
    @DisplayName("a tampered raw model response is detected")
    void tamperedRawResponseDetected() throws IOException {
        byte[] raw = rawResponse();
        String edited = new String(raw, java.nio.charset.StandardCharsets.UTF_8).replace("17840", "17841");
        Verification v = new EvidenceVerifier().verify(evidence(), diff(), summary("summary-valid.json"),
                edited.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(List.of("stored raw model response does not match the recorded hash"), v.mismatches());
    }

    @Test
    @DisplayName("a cited change missing from the recomputed diff is a verification failure, not just a trace note")
    void missingCitedChangeIsAMismatch() throws IOException {
        List<ChangeRecord> withoutQ7 = diff().stream().filter(c -> !c.id().equals("ch_3bc33aeea866")).toList();
        Verification v = new EvidenceVerifier().verify(evidence(), withoutQ7, summary("summary-valid.json"), rawResponse());
        assertFalse(v.intact());
        assertTrue(v.mismatches().contains("claim k3 cites ch_3bc33aeea866, which is not in the recomputed diff"));
    }

    @Test
    @DisplayName("cache identity: language, prompt, model and policy change the key; version labels do not")
    void cacheIdentity() throws IOException {
        SummaryKey k = summary("summary-valid.json").key();
        SummaryKey french = new SummaryKey(k.templateId(), k.market(), k.baseVersionId(), k.baseContentHash(),
                k.targetVersionId(), k.targetContentHash(), "fr-CA", k.promptVersion(), k.modelId(), k.policyVersion());
        SummaryKey newPrompt = new SummaryKey(k.templateId(), k.market(), k.baseVersionId(), k.baseContentHash(),
                k.targetVersionId(), k.targetContentHash(), k.language(), "summary-prompt-v4", k.modelId(),
                k.policyVersion());
        SummaryKey relabelled = new SummaryKey(k.templateId(), k.market(), "v4", k.baseContentHash(),
                "v7", k.targetContentHash(), k.language(), k.promptVersion(), k.modelId(), k.policyVersion());
        assertNotEquals(k.cacheKey(), french.cacheKey());
        assertNotEquals(k.cacheKey(), newPrompt.cacheKey());
        assertEquals(k.cacheKey(), relabelled.cacheKey());
        assertEquals(evidence().cacheKey(), k.cacheKey(), "the March evidence still verifies after a prompt change");
    }
}
