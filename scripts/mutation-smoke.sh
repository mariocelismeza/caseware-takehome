#!/usr/bin/env bash
# Mutation smoke test: each mutation removes one safety guard; the suite must FAIL with test assertion
# failures for every one of them.
#
# Requirements: bash 3.2+, perl 5, JDK 21, Maven 3.9 on PATH. Works on macOS and Linux (no GNU-only sed).
# Usage:  scripts/mutation-smoke.sh [extra mvn args, e.g. -o or -s settings.xml]
# Exit:   0 = all killed; 1 = a mutation survived or could not be judged; 2 = unmutated baseline failed.
#
# Classification needs positive evidence. KILLED requires Surefire to report "Failures: N" with N > 0.
# Compile errors, dependency-resolution errors and other build failures are reported separately and
# never counted as killed.
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
F=src/main/java/com/caseware/updates/fanout
L=src/main/java/com/caseware/updates/lifecycle
S=src/main/java/com/caseware/updates/summary

# name @@ file @@ literal text to find @@ literal replacement
MUTATIONS=(
  "in-memory store ignores fencing token@@$F/InMemoryWorkStore.java@@ && cur.fencingToken() == lease.fencingToken();@@;"
  "JDBC store ignores fencing token@@$F/JdbcWorkStore.java@@AND lease_owner=? AND fencing_token=?\"@@AND lease_owner=? AND fencing_token>=?\""
  "no global permit limit@@$F/InMemoryWorkStore.java@@if (permits[i].isFree(now)) {@@if (true) {"
  "no permit quarantine@@$F/InMemoryWorkStore.java@@expires.plus(permitQuarantine)@@expires"
  "idempotency key changes per attempt@@$F/WorkModel.java@@\":gen-\" + generation;@@\":gen-\" + generation + \":att-\" + attempt;"
  "projection merge not monotonic@@$F/ProjectionSink.java@@if (!newer && !confirms) {@@if (false) {"
  "same-revision conflict trusted@@$F/ProjectionSink.java@@if (sameRevision && !cur.state().sameTemplateState(in)) {@@if (false) {"
  "worker ignores an explicit CONFLICT@@$F/FanOutWorker.java@@if (merged == ProjectionSink.ApplyResult.CONFLICT) {@@if (false) {"
  "worker starts calls past lease budget@@$F/FanOutWorker.java@@if (now.plus(config.callTimeout()).isAfter(deadline)) {@@if (false) {"
  "timeout treated as confirmed termination@@$F/FanOutWorker.java@@e.terminationConfirmed() ? null : deadline@@null"
  "uncertain outcome frees the permit@@$F/InMemoryWorkStore.java@@holdPermit(lease.key(), lease.fencingToken(), hold.plus(permitQuarantine));@@releasePermit(lease.key(), lease.fencingToken());"
  "final-attempt DEAD frees the permit early@@$F/InMemoryWorkStore.java@@items.put(item.key(), withoutLease(item, Status.DEAD,@@releasePermit(item.key(), item.fencingToken()); items.put(item.key(), withoutLease(item, Status.DEAD,"
  "planner checkpoint not resumed@@$F/PublishFanOutPlanner.java@@event.templateId(), event.market(), p.cursor(), pageSize@@event.templateId(), event.market(), null, pageSize"
  "decline suppresses any later offer@@$L/UpdateEligibility.java@@if (e.declinedOffers().contains(offer)) {@@if (!e.declinedOffers().isEmpty()) {"
  "intent advances baseline@@$L/DecisionTransitions.java@@new Transition(with(s, s.appliedVersionId(), s.declinedOffers(), p,@@new Transition(with(s, p.offer().targetVersionId(), s.declinedOffers(), p,"
  "decision events applied as deltas@@$L/DecisionTransitions.java@@return with(s, e.appliedVersionIdAfter(), @@return with(s, e.decision() == Decision.ACCEPT ? e.offer().targetVersionId() : s.appliedVersionId(), "
  "registry lookup ignores product@@$L/VersionRegistry.java@@Optional.ofNullable(byKey.get(new VersionKey(templateId, versionId)))@@byKey.values().stream().filter(x -> x.versionId().equals(versionId)).findFirst()"
  "withdrawal keeps its old registry revision@@$L/VersionRegistry.java@@record(cur.withRevision(++nextRevision, true));@@record(cur.withRevision(cur.registryRevision(), true));"
  "withdraw-before-publish dropped@@$L/VersionRegistry.java@@boolean withdrawn = v.withdrawn() || tombstones.remove(v.key());@@boolean withdrawn = v.withdrawn();"
  "replica watermark = highest revision seen@@$L/VersionRegistry.java@@aheadOfCheckpoint.add(revision);@@checkpoint = revision;"
  "verifier ignores missing citations@@$S/EvidenceVerifier.java@@mismatches.add(\"claim \" + c.id()@@java.util.Objects.requireNonNull(\"claim \" + c.id()"
)

classify() { # $1 = maven log file; prints a verdict
  local log="$1" summary failures
  if grep -q "COMPILATION ERROR" "$log"; then echo "INVALID (does not compile)"; return; fi
  if grep -qE "Could not resolve dependencies|could not be resolved|Could not transfer artifact|Non-resolvable|Failed to read artifact descriptor" "$log"; then
    echo "UNKNOWN (dependency resolution failed)"; return; fi
  summary="$(grep -E "Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9]+, Skipped: [0-9]+$" "$log" | tail -1)"
  if [ -z "$summary" ]; then echo "UNKNOWN (no test results: environment or build failure)"; return; fi
  failures="$(sed -E 's/.*Failures: ([0-9]+).*/\1/' <<< "$summary")"
  if [ "$failures" -gt 0 ]; then echo "KILLED (${summary#*Tests run: })"; return; fi
  if grep -q "BUILD SUCCESS" "$log"; then echo "SURVIVED"; return; fi
  echo "UNKNOWN (tests errored without assertion failures: ${summary#*Tests run: })"
}

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
log="$work/maven.log"

cp -R "$ROOT/pom.xml" "$ROOT/src" "$work/" && mkdir -p "$work/base" && mv "$work/pom.xml" "$work/src" "$work/base/"
(cd "$work/base" && mvn -B "$@" test > "$log" 2>&1)
if ! grep -q "BUILD SUCCESS" "$log"; then
  echo "BASELINE FAILED: the unmutated suite does not pass here; nothing can be judged. Last lines:"
  tail -20 "$log"; exit 2
fi
echo "baseline: $(grep -E "Tests run: [0-9]+, Failures: 0, Errors: 0, Skipped: [0-9]+$" "$log" | tail -1 | sed 's/^\[[A-Z]*\] //')"

bad=0
for m in "${MUTATIONS[@]}"; do
  name="${m%%@@*}"; rest="${m#*@@}"
  file="${rest%%@@*}"; rest="${rest#*@@}"
  from="${rest%%@@*}"; to="${rest#*@@}"
  dir="$work/m"; rm -rf "$dir"; mkdir -p "$dir"; cp -R "$ROOT/pom.xml" "$ROOT/src" "$dir/"
  FROM="$from" TO="$to" perl -0pi -e 's/\Q$ENV{FROM}\E/$ENV{TO}/g' "$dir/$file"
  if cmp -s "$ROOT/$file" "$dir/$file"; then echo "SKIPPED (text not found):  $name"; bad=$((bad+1)); continue; fi
  (cd "$dir" && mvn -B "$@" test > "$log" 2>&1)
  verdict="$(classify "$log")"
  printf '%-42s %s\n' "$name" "$verdict"
  case "$verdict" in KILLED*) ;; *) bad=$((bad+1));; esac
done
[ "$bad" -eq 0 ] && echo "all ${#MUTATIONS[@]} mutations killed by assertion failures" || echo "$bad mutation(s) not killed"
[ "$bad" -eq 0 ]
