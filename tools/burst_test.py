#!/usr/bin/env python3
"""20k NCD order-book burst test. Uses only Python's standard library."""
import argparse
import concurrent.futures as cf
import json
import os
import statistics
import threading
import time
import urllib.error
import urllib.request
import uuid
from collections import Counter

PAN = "ABCDE1234F"
FACE_VALUE_PAISE = 100_000
PAN_LIMIT_PAISE = 100_000_000  # Category IV: Rs 10 lakh
UNITS_PER_REQUEST = 10


def load_env_file():
    path = ".env"
    if not os.path.exists(path):
        return
    with open(path, encoding="utf-8") as f:
        for raw in f:
            line = raw.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, value = line.split("=", 1)
            os.environ.setdefault(key.strip(), value.strip().strip('"').strip("'"))


def request(method, url, payload=None, headers=None, timeout=30, retries=2):
    data = None if payload is None else json.dumps(payload).encode()
    base_headers = {"Content-Type": "application/json"}
    if headers:
        base_headers.update(headers)
    last_error = None
    for attempt in range(retries + 1):
        req = urllib.request.Request(url, data=data, headers=base_headers, method=method)
        started = time.perf_counter()
        try:
            with urllib.request.urlopen(req, timeout=timeout) as response:
                body = response.read().decode()
                if not body:
                    parsed = {}
                else:
                    try:
                        parsed = json.loads(body)
                    except json.JSONDecodeError:
                        parsed = body
                return response.status, parsed, time.perf_counter() - started
        except urllib.error.HTTPError as e:
            body = e.read().decode(errors="replace")
            try:
                parsed = json.loads(body) if body else {}
            except Exception:
                parsed = {"error": body[:300]}
            # Retry only transient server errors. Keep the same idempotency key.
            if e.code >= 500 and attempt < retries:
                last_error = (e.code, parsed, time.perf_counter() - started)
                time.sleep(0.05 * (attempt + 1))
                continue
            return e.code, parsed, time.perf_counter() - started
        except Exception as e:
            last_error = (0, {"error": str(e)}, time.perf_counter() - started)
            if attempt < retries:
                time.sleep(0.05 * (attempt + 1))
                continue
            return last_error
    return last_error


def percentile(values, p):
    if not values:
        return 0.0
    xs = sorted(values)
    index = max(0, min(len(xs) - 1, int((p / 100) * (len(xs) - 1))))
    return xs[index]


def main():
    parser = argparse.ArgumentParser(description="Run the required Category IV burst test.")
    parser.add_argument("--base-url", default=os.getenv("BASE_URL", "http://localhost:8080"))
    parser.add_argument("--requests", type=int, default=20_000)
    parser.add_argument("--workers", type=int, default=200)
    parser.add_argument("--clients", type=int, default=100)
    parser.add_argument("--close-after-seconds", type=float, default=0.35)
    args = parser.parse_args()
    if args.requests < 1 or args.workers < 1 or args.clients < 1:
        parser.error("requests, workers and clients must be positive")

    load_env_file()
    admin_key = os.getenv("ADMIN_API_KEY")
    if not admin_key:
        raise SystemExit("ADMIN_API_KEY not found. Set it in .env or the environment.")
    base = args.base_url.rstrip("/")
    admin_headers = {"X-Admin-Key": admin_key}

    print(f"Target: {base} | requests={args.requests:,} | workers={args.workers} | clients={args.clients}")
    health, _, _ = request("GET", base + "/readyz")
    if health != 200:
        raise SystemExit(f"API is not ready (HTTP {health}). Start the app first.")

    run_id = uuid.uuid4().hex[:10].upper()
    client_tokens = []
    print(f"[1/4] Seeding {args.clients} Category IV client codes sharing one PAN...")
    for i in range(args.clients):
        code = f"B{run_id}{i:04d}"
        status, body, _ = request("POST", base + "/clients",
                                  {"client_code": code, "pan": PAN, "category": "IV"},
                                  admin_headers)
        if status not in (200, 201):
            raise SystemExit(f"Client seed failed ({status}): {body}")
        status, token_body, _ = request("POST", base + "/auth/token", {"client_code": code})
        if status != 200:
            raise SystemExit(f"Token creation failed ({status}): {token_body}")
        client_tokens.append((code, token_body["access_token"]))

    issue_name = "Burst " + run_id
    issue_payload = {
        "name": issue_name,
        "face_value_paise": FACE_VALUE_PAISE,
        "min_units": 10,
        "series": [{"code": "S1", "tenor_months": 24, "coupon_bps": 900, "frequency": "annual", "cap_units": args.requests * UNITS_PER_REQUEST}],
        "categories": [{"code": "IV", "quota_units": args.requests * UNITS_PER_REQUEST,
                        "per_pan_limit_paise": PAN_LIMIT_PAISE}]
    }
    status, issue_body, _ = request("POST", base + "/issues", issue_payload, admin_headers)
    if status != 201:
        raise SystemExit(f"Issue creation failed ({status}): {issue_body}")
    issue_id = issue_body["id"]
    print(f"    Created issue {issue_id} ({issue_name})")

    print(f"[2/4] Launching {args.requests:,} applications; close is scheduled {args.close_after_seconds:.2f}s after launch...")
    start_gate = threading.Event()
    close_result = {}
    def close_issue():
        start_gate.wait()
        time.sleep(max(0.0, args.close_after_seconds))
        close_result["result"] = request("POST", f"{base}/issues/{issue_id}/close", None, admin_headers)
    closer = threading.Thread(target=close_issue, daemon=True)
    closer.start()

    def apply(index):
        code, token = client_tokens[index % len(client_tokens)]
        idem = f"burst-{run_id}-{index}"
        headers = {"Authorization": "Bearer " + token, "Idempotency-Key": idem}
        status, body, elapsed = request(
            "POST", f"{base}/issues/{issue_id}/applications",
            {"lines": [{"series": "S1", "units": UNITS_PER_REQUEST}]},
            headers, timeout=45, retries=2)
        reason = body.get("error", "accepted" if status in (200, 201) else f"http_{status}")
        return status, str(reason), elapsed

    results = []
    with cf.ThreadPoolExecutor(max_workers=args.workers) as pool:
        futures = [pool.submit(apply, i) for i in range(args.requests)]
        start_gate.set()
        done = 0
        for future in cf.as_completed(futures):
            results.append(future.result())
            done += 1
            if done % 2000 == 0:
                print(f"    completed {done:,}/{args.requests:,}")
    closer.join(timeout=60)

    print("[3/4] Collecting final issue state...")
    state_status, state, _ = request("GET", f"{base}/issues/{issue_id}")
    if state_status != 200:
        raise SystemExit(f"Could not fetch issue state ({state_status}): {state}")
    metrics_status, metrics_text, _ = request("GET", base + "/metrics")
    counts = Counter()
    latencies = []
    server_errors = 0
    for status, reason, elapsed in results:
        latencies.append(elapsed * 1000)
        if status >= 500 or status == 0:
            server_errors += 1
        if status in (200, 201):
            counts["accepted"] += 1
        else:
            counts[reason] += 1

    category = next((x for x in state.get("categories", []) if x.get("code") == "IV"), {})
    quota = int(category.get("quota_units", 0))
    accepted_now = int(category.get("accepted_units", 0))
    available = int(category.get("available_units", 0))
    series = next((x for x in state.get("series", []) if x.get("code") == "S1"), {})
    series_ok = int(series.get("accepted_units", 0)) + int(series.get("available_units", 0)) == int(series.get("cap_units", -1))
    category_ok = accepted_now + available == quota

    print("[4/4] Burst report")
    print(f"    HTTP accepted (201 + idempotent 200): {counts['accepted']:,}")
    print("    Declined by reason:")
    for reason, count in sorted(counts.items()):
        if reason != "accepted":
            print(f"      {reason}: {count:,}")
    print(f"    5xx/network failures: {server_errors:,}")
    print(f"    Latency p50: {percentile(latencies, 50):.1f} ms | p99: {percentile(latencies, 99):.1f} ms")
    print(f"    Issue status: {state.get('status')}")
    print(f"    Category IV: accepted={accepted_now:,}, available={available:,}, quota={quota:,} | reconciled={category_ok}")
    print(f"    Series S1: accepted={series.get('accepted_units')}, available={series.get('available_units')}, cap={series.get('cap_units')} | reconciled={series_ok}")
    if close_result.get("result"):
        close_status, close_body, _ = close_result["result"]
        print(f"    Mid-burst close: HTTP {close_status}, {close_body}")
    else:
        print("    Mid-burst close: no response recorded")
    print(f"    Metrics endpoint: HTTP {metrics_status}")
    if metrics_status == 200:
        for metric in ("ncd_applications_accepted_total", "ncd_applications_declined_total",
                       "ncd_units_available", "ncd_series_units_available", "ncd_withdrawals_total",
                       "ncd_http_request_duration_seconds"):
            print(f"      {metric}: {'present' if metric in metrics_text else 'MISSING'}")

    passed = server_errors == 0 and category_ok and series_ok and close_result.get("result", (0,))[0] == 200
    print("\nRESULT:", "PASS (burst/reconciliation checks)" if passed else "FAIL — inspect the report and server logs")
    print("Note: this measures one local run; it is not a guarantee of production capacity.")
    raise SystemExit(0 if passed else 1)


if __name__ == "__main__":
    main()
