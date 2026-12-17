# AI-Assisted Engineering Approach

**Caseware — Staff Java Developer Technical Assessment**  
Mario Celis

## 1. Development approach

I used ChatGPT and Claude as engineering assistants throughout this assessment, following a structured workflow focused on requirement coverage, architectural tradeoffs, correctness, resilience, and reproducible validation.

The workflow began with the original exercise and the recruiter's recommendations, which I used to establish acceptance criteria and guide successive implementation and review iterations.

ChatGPT assisted with requirements analysis, architectural alternatives, acceptance criteria, and technical review. Claude assisted with implementation, documentation, test development, and iterative refinement, generating the Java implementation and supporting artifacts.

The approach combined AI-assisted development, cross-review, automated verification, and a final build that I executed personally.

## 2. Critical evaluation and refinement

AI-generated output was not treated as inherently correct. The solution underwent multiple review and verification cycles, including the following representative examples:

| Area | Refinement |
|---|---|
| Architectural efficiency | The full per-publication fan-out approach was challenged because of its downstream capacity and cost implications. Regional metadata projections and targeted verification were selected instead. |
| Distributed-system correctness | Review identified weaknesses involving expired leases, uncertain downstream outcomes, and premature permit release. The implementation was refined using fencing, deadlines, permit quarantine, and regression tests. |
| Version lifecycle | Out-of-order events, withdrawals, replication gaps, and conflicting observations required explicit handling rather than assumptions about sequential event delivery. |
| Build reproducibility | An initially generated Maven plugin coordinate was unavailable in Maven Central. It was replaced with an official release, followed by a successful clean build on my machine. |

These refinements reinforced the importance of explicit system invariants, failure-oriented testing, and evidence-based validation when working with AI-generated implementations.

## 3. Verification

I personally executed the final clean Maven build against Maven Central using Java 21.

The result was:

- 119 automated tests executed.
- Zero failures, errors, or skipped tests.
- Successful build and artifact generation.

Additional AI-assisted validation included compilation with warnings treated as errors, targeted distributed-system failure scenarios, and 21 mutation checks reported as successful in the Linux development environment.

These checks provide evidence for the implemented behavior but do not replace human engineering review or production integration testing.

## 4. Guiding engineers in the use of AI

For engineering teams working on this system, I would establish the following practices:

- Define requirements, contracts, and system invariants before generating implementations.
- Require reproducible tests covering concurrency, retries, crashes, and recovery.
- Review AI-generated code against architectural decisions and security requirements.
- Protect confidential customer information and restrict the data exposed to AI tools.
- Version prompts, models, and evaluation policies.
- Maintain traceability between generated outputs and their supporting evidence.
- Keep engineering accountability with the responsible human engineer.

AI should accelerate engineering activities without becoming the authority that determines correctness.

## 5. Where AI should not be trusted

In audit and compliance environments, AI must not independently determine regulatory obligations, accounting interpretations, materiality, or professional conclusions.

A generated summary can be structurally valid and still contain a misleading interpretation. For that reason, the proposed architecture combines deterministic validation, evidence traceability, evaluation policies, human review for HIGH-materiality changes, and a deterministic fallback.

Similarly, distributed-system guarantees and cost estimates must be supported by executable tests, explicit contracts, and transparent assumptions rather than AI-generated assertions.

The remaining production assumptions, external dependencies, and intentionally unimplemented components are documented in the architecture and README.

The scope of verification for this assessment includes automated testing, AI-assisted technical reviews, and my personal build validation. It does not imply production certification or a complete manual code audit.