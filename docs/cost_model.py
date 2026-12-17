#!/usr/bin/env python3
"""Reproducible arithmetic behind docs/architecture.md section 4.  Run: python3 docs/cost_model.py

Units: USD; calendar month = 730 h = 43,800 min (AWS billing convention); 52/12 weeks per month.
Price status:  OFFICIAL = read on the aws.amazon.com pricing page for the service (us-east-1),
               AWS-DOC  = AWS documentation or AWS blog (pricing table did not render),
               EST      = estimate, not verified.
Retrieved 2026-12-16/17. CA/EU regions modelled at +10 % (EST). Workload numbers are ASSUMPTIONS
unless they come from the brief. The missing budget X is not invented: the output is a condition on X.
"""

PRICES = {  # key: (USD, billing unit, status, source)
    "ddb_wru": (0.625e-6, "write request unit", "OFFICIAL", "aws.amazon.com/dynamodb/pricing/on-demand"),
    "ddb_rru": (0.125e-6, "read request unit", "OFFICIAL", "same; txn = 2 units per item"),
    "ddb_gb": (0.25, "GB-month", "OFFICIAL", "same"),
    "ddb_pitr_gb": (0.20, "GB-month", "OFFICIAL", "same"),
    "fargate_vcpu_s": (0.000011244, "vCPU-second", "OFFICIAL", "aws.amazon.com/fargate/pricing"),
    "fargate_gb_s": (0.000001235, "GB-second", "OFFICIAL", "same"),
    "lambda_req": (0.20e-6, "request", "OFFICIAL", "aws.amazon.com/lambda/pricing"),
    "lambda_gb_s": (0.0000166667, "GB-second", "OFFICIAL", "same"),
    "eventbridge_event": (1.00e-6, "custom event", "OFFICIAL", "aws.amazon.com/eventbridge/pricing"),
    "sqs_req": (0.40e-6, "request (64 KB)", "AWS-DOC", "docs.aws.amazon.com solutions cost tables"),
    "s3_gb": (0.023, "GB-month", "AWS-DOC", "S3 product page / AWS docs"),
    "s3_put": (0.005e-3, "PUT request", "AWS-DOC", "AWS docs"),
    "cw_log_gb": (0.50, "GB ingested", "OFFICIAL", "aws.amazon.com/cloudwatch/pricing (examples)"),
    "cw_metric": (0.30, "metric-month", "OFFICIAL", "same"),
    "cw_alarm": (0.10, "alarm-month", "OFFICIAL", "same"),
    "kms_key": (1.00, "key-month", "OFFICIAL", "aws.amazon.com/kms/pricing"),
    "sonnet_in": (3.00e-6, "input token", "OFFICIAL", "aws.amazon.com/bedrock/pricing (Sonnet standard tier)"),
    "sonnet_out": (15.00e-6, "output token", "OFFICIAL", "same"),
    "haiku_in": (1.00e-6, "input token", "AWS-DOC", "AWS blog, Haiku 4.5 on Bedrock"),
    "haiku_out": (5.00e-6, "output token", "AWS-DOC", "same"),
    "eb_archive_gb": (0.10, "GB archived (processing)", "OFFICIAL", "aws.amazon.com/eventbridge/pricing (example)"),
    "eb_archive_store_gb": (0.023, "GB-month archive storage", "OFFICIAL", "same"),
    "apigw_http_req": (1.00e-6, "HTTP API request", "EST", "not verified on 2026-12-17"),
    "s3_gir_gb": (0.004, "GB-month Glacier Instant Retrieval", "EST", "not verified on 2026-12-17"),
    "reviewer_hour": (75.0, "content-reviewer hour, loaded", "EST", "assumption; replace with Caseware's rate"),
}
P = {k: v[0] for k, v in PRICES.items()}

# ---- Brief ------------------------------------------------------------------------------
FIRMS, ENG, PRODUCTS, MEDIAN_FIRM, LARGEST_FIRM = 4_000, 800_000, 40, 40, 40_000
MONTH_H, MONTH_MIN, WEEKS_PER_MONTH = 730, 730 * 60, 52 / 12
PUBLISHES = PRODUCTS * WEEKS_PER_MONTH          # 173.3 per calendar month (160 per 4-week month)
PER_PRODUCT = ENG / PRODUCTS

# ---- Assumptions (each one is a knob) ----------------------------------------------------
A = dict(
    regions=3, C=50,                    # agreed concurrent loads PER REGION (A4)
    retry=0.05,                         # extra loads from retries / crash repeats
    organic=0.0,                        # share of backfill avoided by organic opens (0 = conservative)
    spot_check_weekly=0.001,            # 0.1 % of engagements re-verified per week
    suspect_monthly=0.0005,             # repairs after reconciliation mismatches
    users=50_000, views_per_day=20, workdays=21, rru_per_view=4,
    decisions_per_eng=2, opens_per_eng=10,
    baselines_per_publish=10, languages=1,
    gen_in=18_000, gen_out=2_000, ver_in=50_000, ver_out=3_000, llm_retry=0.10, eval_pairs=400,
    log_gb=20, metrics_per_region=40, alarms_per_region=25, kms_keys=9,
    uplift=1.10, vpc_endpoints=0.0, api_gateway=True,
    high_share=0.30,                   # share of publishes containing HIGH-materiality changes
    reviewed_baselines=3,              # pairs per high-risk publish reviewed by a human (most-used baselines)
    review_minutes=10,
    evidence_gb_month=3.5,             # decision records 1.6 M x 2 KB + summary bundles
)


def rru_per_view_derived():
    """Eventually consistent: 0.5 RRU per 4 KB read, rounded up per query."""
    blocks = lambda kb: max(1, -(-kb // 4)) * 0.5
    median = blocks(int(11 * 0.12) + 1)          # ~11 counter items x 120 B
    largest = blocks(int(40 * 20 * 2 * 0.12))    # 40 products x 20 baselines x 2 decline variants
    drill = blocks(int(50 * 0.3))                # 50 rows x 300 B per page, on half of the views
    share_largest = LARGEST_FIRM / ENG           # views assumed proportional to engagements
    return (1 - share_largest) * (median + 0.5 * drill) + share_largest * (largest + 0.5 * drill)


def per_month(a):
    creations = ENG / 12
    decisions = ENG * a["decisions_per_eng"]
    observations = ENG * a["opens_per_eng"]
    events = creations + decisions + observations
    views = a["users"] * a["views_per_day"] * a["workdays"]
    pairs = PUBLISHES * a["baselines_per_publish"] * a["languages"]
    llm_pair = (a["gen_in"] * P["sonnet_in"] + a["gen_out"] * P["sonnet_out"]
                + a["ver_in"] * P["haiku_in"] + a["ver_out"] * P["haiku_out"])
    reg = lambda usd: usd / a["regions"] * (1 + (a["regions"] - 1) * a["uplift"])
    fargate_task_h = 0.5 * P["fargate_vcpu_s"] * 3600 + 1 * P["fargate_gb_s"] * 3600
    items = {
        "Bedrock summaries": pairs * llm_pair * (1 + a["llm_retry"]),
        "Bedrock evaluation runs": a["eval_pairs"] * llm_pair,
        "Fargate worker (1 task x 0.5 vCPU/1 GB per region)": reg(a["regions"] * MONTH_H * fargate_task_h),
        "CloudWatch logs, metrics, alarms": reg(a["log_gb"] * P["cw_log_gb"] + a["regions"] * (
            a["metrics_per_region"] * P["cw_metric"] + a["alarms_per_region"] * P["cw_alarm"])),
        "Lambda status API (100 ms, 512 MB)": reg(views * (P["lambda_req"] + 0.1 * 0.5 * P["lambda_gb_s"])),
        "DynamoDB writes (txn 4 items x 2 + GSI 2; intent 1)": reg(((creations + decisions) * 10 + decisions) * P["ddb_wru"]),
        "DynamoDB reads (views, observations, registry refresh, polling)": reg((
            views * a["rru_per_view"] + observations
            + a["regions"] * 50 * 12 * MONTH_MIN * 0.5          # 50 API containers refresh by seq every 5 s
            + a["regions"] * 4 * 30 * MONTH_MIN * 0.5           # worker polls 4 shards every 2 s
        ) * P["ddb_rru"]),
        "DynamoDB storage + PITR (~9 GB)": reg(9 * (P["ddb_gb"] + P["ddb_pitr_gb"])),
        "EventBridge + SQS + Lambda projector (batch 10)": reg(events * P["eventbridge_event"]
            + (events * 1.2 + a["regions"] * 657_000 - 1e6) * P["sqs_req"]
            + events / 10 * (P["lambda_req"] + 0.2 * 0.25 * P["lambda_gb_s"])),
        "S3 Object Lock evidence (PUT per decision, year-1 storage)": reg(decisions * P["s3_put"] + 21 * P["s3_gb"]),
        "KMS keys (S3 bucket keys enabled)": reg(a["kms_keys"] * P["kms_key"] + 0.5),
        "API Gateway HTTP API for the status API (EST)": reg(views * P["apigw_http_req"]) if a["api_gateway"] else 0,
        "Summary orchestration (SQS + Lambda 60 s x 1 GB per pair)":
            pairs * (1 + a["llm_retry"]) * (60 * 1 * P["lambda_gb_s"] + P["lambda_req"] + 3 * P["sqs_req"]),
        "EventBridge archive (90-day retention, for replay)":
            reg(events * 1e-6 * (P["eb_archive_gb"] + 3 * P["eb_archive_store_gb"])),
        "Registry replication (global table, template events forwarded)":
            (PUBLISHES + 5) * (a["regions"] - 1) * (P["ddb_wru"] + P["eventbridge_event"]),
        "Dedicated VPC endpoints (0 if existing VPC egress is reused)": a["vpc_endpoints"],
    }
    review_hours = PUBLISHES * a["high_share"] * a["reviewed_baselines"] * a["languages"] * a["review_minutes"] / 60
    return items, dict(events=events, views=views, pairs=pairs, llm_pair=llm_pair,
                       review_hours=review_hours, review_usd=review_hours * P["reviewer_hour"])


def one_time(a, backfill_loads):
    fargate_task_h = 0.5 * P["fargate_vcpu_s"] * 3600 + 1 * P["fargate_gb_s"] * 3600
    llm_pair = (a["gen_in"] * P["sonnet_in"] + a["gen_out"] * P["sonnet_out"]
                + a["ver_in"] * P["haiku_in"] + a["ver_out"] * P["haiku_out"])
    return {
        "DynamoDB writes (~21 WRU per backfilled engagement)": backfill_loads * 21 * P["ddb_wru"],
        "Extra Fargate task per region for the 12-day backfill": a["regions"] * 12 * 24 * fargate_task_h,
        "CloudWatch logs for backfill (1 KB per load)": backfill_loads * 1e-6 * P["cw_log_gb"],
        "Launch summaries for live pairs (40 products x 20 baselines)": 800 * llm_pair * (1 + a["llm_retry"]),
    }


def loads(a):
    backfill = ENG * (1 - a["organic"]) * (1 + a["retry"])
    steady = ENG * (a["spot_check_weekly"] * WEEKS_PER_MONTH + a["suspect_monthly"]) * (1 + a["retry"])
    approach_a = PUBLISHES * PER_PRODUCT
    return backfill, steady, approach_a


if __name__ == "__main__":
    print("## Scale and capacity\n")
    _, _, la = loads(A)
    conc_a = la / MONTH_MIN
    agg = A["regions"] * A["C"]
    rows = [
        ("avg engagements per firm (median 40, skew 5x)", ENG / FIRMS),
        ("avg engagements per product", PER_PRODUCT),
        ("publishes per calendar month (160 per 4-week month)", PUBLISHES),
        ("Approach A loads per month", la),
        ("Approach A sustained concurrent loads, all regions", conc_a),
        ("  share of aggregate capacity 3 x C", conc_a / agg),
        ("  region share above which A exceeds that region's C", A["C"] / conc_a),
        ("  hours per avg publish, region with 1/3 of engagements", PER_PRODUCT / 3 / A["C"] / 60),
        ("  hours per avg publish, everything in one region", PER_PRODUCT / A["C"] / 60),
    ]
    b, s, _ = loads(A)
    rows += [
        ("backfill loads (incl. retries)", b),
        ("backfill days if all in one region", b / A["C"] / 1440),
        ("backfill days with an even 3-region split", b / 3 / A["C"] / 1440),
        ("hours until every firm <= 40 engagements is verified (all in one region, upper bound)",
         MEDIAN_FIRM * FIRMS / A["C"] / 60),
        ("steady-state loads per month (spot checks + repairs + retries)", s),
    ]
    for n, v in rows:
        print(f"- {n}: {v:,.2f}")

    def table(a, title):
        items, d = per_month(a)
        print(f"\n## {title}\n")
        total = 0
        for n, v in items.items():
            total += v
            print(f"| {n} | {v:,.0f} |")
        print(f"| **AWS total** | **{total:,.0f}** |")
        print(f"(pairs/month {d['pairs']:,.0f}; LLM $/pair {d['llm_pair']:.3f}; events {d['events']:,.0f}; views {d['views']:,.0f})")
        return total, d

    print(f"\nRRU per dashboard view, derived: {rru_per_view_derived():.2f} (model uses {A['rru_per_view']}, conservative)")
    base, base_d = table(A, "Steady-state monthly AWS cost (base)")
    pess = dict(A, baselines_per_publish=40, languages=2, gen_in=90_000, ver_in=250_000, ver_out=15_000,
                rru_per_view=10, decisions_per_eng=4, log_gb=40, llm_retry=0.25, vpc_endpoints=175.0,
                reviewed_baselines=40)
    worst, worst_d = table(pess, "Pessimistic monthly AWS cost (4x baselines, 2 languages, 5x diff incl. verifier, endpoints)")

    print("\n## Human review (operational labour; counts toward X only if Caseware includes labour)\n")
    for name, d in (("base", base_d), ("pessimistic (every pair reviewed, 2 languages)", worst_d)):
        print(f"- {name}: {d['review_hours']:,.0f} h x ${P['reviewer_hour']:.0f} = ${d['review_usd']:,.0f}/month")
    print(f"- each further high-risk pair: {A['review_minutes']} min x ${P['reviewer_hour']:.0f}/h = "
          f"${A['review_minutes'] / 60 * P['reviewer_hour']:.2f}, or it keeps the deterministic fallback")
    print("- registry change log: ~178 entries/month (publishes + withdrawals); gap-triggered full reloads ~2.5 MB each: negligible")

    mature = (A["evidence_gb_month"] * 84) * P["s3_gb"]
    tiered = A["evidence_gb_month"] * 3 * P["s3_gb"] + A["evidence_gb_month"] * 81 * P["s3_gir_gb"]
    print("\n## Retention maturity (year 7, 84 months of evidence)\n")
    print(f"- S3 Standard only: {A['evidence_gb_month']*84:,.0f} GB -> ${mature:,.2f}/month (year-1 model uses 21 GB)")
    print(f"- Standard 90 days then Glacier IR (EST): ${tiered:,.2f}/month")
    print(f"- EventBridge replay when used: 30 days of events = ${base_d['events'] * P['eventbridge_event']:,.2f} per replay")

    ot = one_time(A, b)
    ot_total = sum(ot.values())
    print("\n## One-time migration\n")
    for n, v in ot.items():
        print(f"- {n}: ${v:,.2f}")
    print(f"- AWS one-time total: ${ot_total:,.0f}")
    print(f"- Golden set labelling: 100 pairs x 30 min = 50 h x ${P['reviewer_hour']:.0f} = ${50 * P['reviewer_hour']:,.0f} (labour)")
    print(f"- downstream loads: {b:,.0f} x u")
    print("\n## Unpriced downstream dependency (u = engagement-team cost per one-minute load)\n")
    for u in (0.002, 0.01, 0.05):
        print(f"- u=${u}: one-time ${b*u:,.0f}; B' monthly ${s*u:,.0f}; Approach A monthly ${la*u:,.0f}")
    print("\n## Condition on X\n")
    print(f"- AWS only, base:        X > {base:,.0f} + {s:,.0f}*u")
    print(f"- incl. review labour:   X > {base + base_d['review_usd']:,.0f} + {s:,.0f}*u")
    print(f"- AWS only, pessimistic: X > {worst:,.0f} + {s:,.0f}*u")
    print(f"- one-time migration (separate or amortised): {ot_total:,.0f} + {b:,.0f}*u (+ labour {50 * P['reviewer_hour']:,.0f})")
