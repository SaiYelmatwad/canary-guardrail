#!/usr/bin/env python3
"""bench.py traffic.jsonl final-report.json [failed-report.json] --release ID
Prints the four benchmark metrics. Ground truth comes only from the load generator."""
import argparse, json
from datetime import datetime

def ts(s):
    return datetime.fromisoformat(s.replace("Z", "+00:00"))

def metrics(rows, final, failed, release, since=None):
    orders = {}
    for r in rows:
        if "error" not in r:
            orders.setdefault(r["orderId"], r)
    carts = {}
    for o in sorted(orders.values(), key=lambda o: ts(o["createdAt"])):
        carts.setdefault(o["cartId"], []).append(o)
    truth = {o["orderId"] for o in orders.values()
             if o["totalPaise"] != o["expectedPaise"] or o["paymentPaise"] != o["totalPaise"]}
    truth |= {o["orderId"] for group in carts.values() for o in group[1:]}
    # Deployment window: from --since (default: first order) to the last order the canary served.
    served = [ts(o["createdAt"]) for o in orders.values() if o["releaseId"] == release]
    window = [o for o in orders.values() if served and ts(o["createdAt"]) <= max(served)
              and (since is None or ts(o["createdAt"]) >= ts(since))]
    bad_in_window = sum(o["orderId"] in truth for o in window)
    reported = {v["orderId"] for v in final["violations"]}
    canary = [o for o in orders.values() if o["releaseId"] == release]
    m = {"orders": len(orders), "canaryOrders": len(canary), "badOrders": len(truth),
         "requestErrors": sum("error" in r for r in rows),
         "blastRadiusPct": round(100 * bad_in_window / len(window), 2) if window else None,
         "canarySharePct": round(100 * sum(o["releaseId"] == release for o in window) / len(window), 2) if window else None,
         "recallPct": round(100 * len(truth & reported) / len(truth), 2) if truth else None,
         "precisionPct": round(100 * len(truth & reported) / len(reported), 2) if reported else None,
         "timeToDetectSec": None, "rollbackLatencySec": None}
    if failed:
        verdict = ts(failed["evaluatedAt"])
        if truth:
            m["timeToDetectSec"] = round((verdict - min(ts(orders[i]["createdAt"]) for i in truth)).total_seconds(), 2)
        if canary:
            m["rollbackLatencySec"] = round(max(0, (max(ts(o["createdAt"]) for o in canary) - verdict).total_seconds()), 2)
    return m

if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("traffic"); p.add_argument("final"); p.add_argument("failed", nargs="?")
    p.add_argument("--release", required=True)
    p.add_argument("--since", help="deployment start, ISO-8601 UTC")
    a = p.parse_args()
    with open(a.traffic) as f:
        rows = [json.loads(line) for line in f]
    load = lambda path: json.load(open(path)) if path else None
    print(json.dumps(metrics(rows, load(a.final), load(a.failed), a.release, a.since), indent=2))
