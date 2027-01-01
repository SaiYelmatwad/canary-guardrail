#!/usr/bin/env python3
"""Synthetic traffic with its own ground truth. Standard library only.
AWS:   loadgen.py --url http://ALB --requests 6000 --rps 10
Local: loadgen.py --local   (simulates the 90/10 split and the rollback)"""
import argparse, json, os, random, time, urllib.request, uuid
from concurrent.futures import ThreadPoolExecutor

PRICES = {"SKU-A": 49999, "SKU-B": 19999, "SKU-C": 101}

def expected(lines, coupon):
    sub = sum(PRICES[s] * q for s, q in lines.items())
    return sub - sub // 10 if coupon else sub

def post(url, key, body):
    req = urllib.request.Request(url + "/orders", json.dumps(body).encode(),
                                 {"Content-Type": "application/json", "Idempotency-Key": key})
    with urllib.request.urlopen(req, timeout=10) as r:
        return json.load(r)

def one(i, run, a):
    rng = random.Random(f"{run}-{i}")
    lines = {s: rng.randint(1, 3) for s in rng.sample(list(PRICES), rng.randint(1, 3))}
    body = {"customerId": f"c{rng.randint(1, 500)}", "cartId": f"{run}-{i}",
            "coupon": "SAVE10" if rng.random() < 0.5 else None, "lines": lines}
    key = str(uuid.uuid4())
    out = []
    for _ in range(2 if rng.random() < 0.2 else 1):   # 20% are client retries
        url = a.url
        if a.local:
            rolled_back = os.path.exists(a.verdict) and json.load(open(a.verdict))["verdict"] == "FAILED"
            url = "http://127.0.0.1:8082" if not rolled_back and rng.random() < 0.10 else "http://127.0.0.1:8081"
        try:
            o = post(url, key, body)
            o.update(cartId=body["cartId"], expectedPaise=expected(lines, body["coupon"]))
            out.append(o)
        except Exception as e:
            out.append({"cartId": body["cartId"], "error": str(e)})
    return out

def main():
    p = argparse.ArgumentParser()
    p.add_argument("--url"); p.add_argument("--local", action="store_true")
    p.add_argument("--requests", type=int, default=2500); p.add_argument("--rps", type=float, default=40)
    p.add_argument("--out", default="reports/traffic.jsonl"); p.add_argument("--verdict", default="reports/verdict.json")
    a = p.parse_args()
    if not a.local and not a.url: p.error("--url or --local is required")
    os.makedirs(os.path.dirname(a.out) or ".", exist_ok=True)
    run = uuid.uuid4().hex[:8]
    with ThreadPoolExecutor(20) as pool, open(a.out, "w") as f:
        futures = []
        for i in range(a.requests):
            futures.append(pool.submit(one, i, run, a))
            time.sleep(1 / a.rps)
        errors = 0
        for fut in futures:
            for row in fut.result():
                errors += "error" in row
                f.write(json.dumps(row) + "\n")
    print(f"sent={a.requests} errors={errors} log={a.out}")

if __name__ == "__main__":
    main()
