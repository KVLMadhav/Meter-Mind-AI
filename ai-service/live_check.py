"""Explains 10 prepared findings with the live model and records what happened. THIS COSTS MONEY.

It prints the most the run can cost and stops unless --budget-usd covers it.

  AI_MODEL=... ANTHROPIC_API_KEY=... python live_check.py --input-price 1.00 --output-price 5.00 --budget-usd 0.10

Prices are US dollars per million tokens; take them from the provider's price page on the day. Edit
live_findings.json to choose other findings. Result: ../docs/ai/live-explanations.json
"""
import argparse
import datetime
import json
import os
import pathlib
import re

import app as service

HERE = pathlib.Path(__file__).resolve().parent
OUT = HERE.parent / "docs" / "ai" / "live-explanations.json"

def load():
    return json.loads((HERE / "live_findings.json").read_text())

def to_request(finding):
    return service.Request.model_validate({"topic": finding["topic"], "evidence": finding["evidence"]})

def most_it_can_cost(requests, input_price, output_price):
    """Upper bound: at most one token per character sent, and every answer as long as allowed."""
    characters = sum(len(json.dumps(service.live_request(r, "m"))) for r in requests)
    return (characters * input_price + len(requests) * service.MAX_OUTPUT_TOKENS * output_price) / 1_000_000

def numbers(value):
    return set(re.findall(r"\d+(?:\.\d+)?", re.sub(r"(?<=\d),(?=\d)", "", value)))

def check(finding, answer):
    """For each kept claim: does the cited evidence exist, and does every number in the text appear in it?"""
    evidence = {e["id"]: json.dumps(e["data"]) for e in finding["evidence"]}
    result = []
    for field in ("observed_facts", "calculations", "hypotheses"):
        for claim in answer[field]:
            cited = " ".join(evidence.get(i, "") for i in claim["evidence_ids"])
            result.append({"field": field, "text": claim["text"], "evidence_ids": claim["evidence_ids"],
                           "cites_real_evidence": all(i in evidence for i in claim["evidence_ids"]),
                           "numbers_not_in_cited_evidence": sorted(numbers(claim["text"]) - numbers(cited))})
    return result

def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--input-price", type=float, required=True)
    parser.add_argument("--output-price", type=float, required=True)
    parser.add_argument("--budget-usd", type=float, default=0.0)
    args = parser.parse_args(argv)
    findings = load()
    requests = [to_request(f) for f in findings]
    most = most_it_can_cost(requests, args.input_price, args.output_price)
    print(f"{len(requests)} calls, at most ${most:.4f}")
    if most > args.budget_usd:
        raise SystemExit("Not started: pass --budget-usd with at least that amount to allow it.")
    runs = []
    for finding, request in zip(findings, requests):
        text, used = service.call_live_model(request)
        try:
            raw = service.Answer.model_validate_json(text)
        except service.ValidationError:
            runs.append({"name": finding["name"], "used": used, "invalid_answer": text})
            continue
        answer = service.validate(raw, {e.id for e in request.evidence})
        runs.append({"name": finding["name"], "used": used, "answer": answer, "claims": check(finding, answer)})
        print(finding["name"], used)
    cost = sum(r["used"]["input_tokens"] * args.input_price + r["used"]["output_tokens"] * args.output_price for r in runs) / 1_000_000
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps({"at": datetime.datetime.now(datetime.timezone.utc).isoformat(), "cost_usd": round(cost, 6),
                               "prices_usd_per_million_tokens": {"input": args.input_price, "output": args.output_price},
                               "runs": runs}, indent=2) + "\n")
    print(f"cost ${cost:.4f}, saved {OUT}")

if __name__ == "__main__":
    main()
