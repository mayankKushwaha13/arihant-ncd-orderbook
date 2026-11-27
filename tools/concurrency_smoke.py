#!/usr/bin/env python3
"""Black-box concurrency smoke tests for a running Arihant NCD API.

Uses only Python's standard library. Does not reset or delete database data.
Run from the project root: python tools/concurrency_smoke.py
"""
from __future__ import annotations

import concurrent.futures
import getpass
import json
import os
import sys
import time
import urllib.error
import urllib.request
import uuid

BASE_URL = os.getenv("NCD_BASE_URL", "http://localhost:8080").rstrip("/")
WORKERS = 50


def request(method: str, path: str, *, body=None, headers=None, timeout=45):
    data = None if body is None else json.dumps(body).encode()
    h = {"Content-Type": "application/json"}
    if headers:
        h.update(headers)
    req = urllib.request.Request(BASE_URL + path, data=data, headers=h, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as response:
            raw = response.read().decode()
            return response.status, response.headers, json.loads(raw) if raw else {}
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode()
        try:
            payload = json.loads(raw) if raw else {}
        except json.JSONDecodeError:
            payload = {"raw": raw}
        return exc.code, exc.headers, payload


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def admin_headers(key):
    return {"X-Admin-Key": key}


def make_pan(seed: str) -> str:
    """Create a deterministic, valid-format PAN for isolated test clients."""
    seed = (seed.upper() + "0" * 10)[:10]
    letters = "".join(chr(ord("A") + int(ch, 16) % 26) for ch in seed[:5])
    digits = str(int(seed[5:9], 16) % 10000).zfill(4)
    final_letter = chr(ord("A") + int(seed[9], 16) % 26)
    return f"{letters}{digits}{final_letter}"


def create_client(key, code, pan, category):
    status, _, payload = request("POST", "/clients", body={
        "client_code": code, "pan": pan, "category": category
    }, headers=admin_headers(key))
    require(status == 201, f"Create client {code}: HTTP {status} {payload}")


def token(code):
    status, _, payload = request("POST", "/auth/token", body={"client_code": code})
    require(status == 200 and payload.get("access_token"), f"Token for {code}: HTTP {status} {payload}")
    return payload["access_token"]


def create_issue(key, name, *, category_i_quota=5000, category_iv_quota=2000,
                 series=None, per_pan_limit=100_000_000):
    series = series or [{"code": "S1", "tenor_months": 12, "coupon_bps": 800,
                         "frequency": "annual", "cap_units": 5000}]
    categories = [
        {"code": "I", "quota_units": category_i_quota, "per_pan_limit_paise": None},
        {"code": "IV", "quota_units": category_iv_quota,
         "per_pan_limit_paise": per_pan_limit},
    ]
    status, _, payload = request("POST", "/issues", body={
        "name": name, "face_value_paise": 100000, "min_units": 10,
        "series": series, "categories": categories
    }, headers=admin_headers(key))
    require(status == 201, f"Create issue: HTTP {status} {payload}")
    return payload["id"]


def apply(issue, bearer, idem, lines):
    return request("POST", f"/issues/{issue}/applications",
                   body={"lines": lines}, headers={
                       "Authorization": f"Bearer {bearer}", "Idempotency-Key": idem
                   })


def main():
    print(f"Target API: {BASE_URL}")
    status, _, health = request("GET", "/readyz")
    require(status == 200, f"API is not ready: HTTP {status} {health}")

    admin_key = os.getenv("ADMIN_API_KEY") or getpass.getpass("ADMIN_API_KEY: ")
    suffix = uuid.uuid4().hex[:10].upper()
    issue_name = f"Concurrency Smoke {suffix}"
    issue = create_issue(admin_key, issue_name)

    # Same idempotency scope/body from 50 simultaneous requests.
    client_i = f"TSTI{suffix}"[:32]
    create_client(admin_key, client_i, make_pan(suffix), "I")
    bearer_i = token(client_i)
    shared_key = f"same-key-{suffix}"
    print("[1/5] 50-way idempotency race ...", flush=True)
    with concurrent.futures.ThreadPoolExecutor(max_workers=WORKERS) as pool:
        results = list(pool.map(lambda _: apply(issue, bearer_i, shared_key,
                                                [{"series": "S1", "units": 10}]), range(WORKERS)))
    statuses = [r[0] for r in results]
    accepted = sum(code == 201 for code in statuses)
    replayed = sum(code == 200 and str(h.get("Idempotent-Replay", "")).lower() == "true"
                   for code, h, _ in results)
    errors = [(code, payload) for code, _, payload in results if code not in (200, 201)]
    require(accepted == 1 and replayed == WORKERS - 1 and not errors,
            f"Idempotency race failed: accepted={accepted}, replayed={replayed}, errors={errors[:3]}")
    app_id = next(payload["application_id"] for code, _, payload in results if code == 201)
    print(f"    PASS: {accepted} created, {replayed} replays")

    # Ten concurrent withdrawal requests for one application.
    print("[2/5] 10-way withdrawal race ...", flush=True)
    with concurrent.futures.ThreadPoolExecutor(max_workers=10) as pool:
        withdrawals = list(pool.map(lambda _: request(
            "POST", f"/applications/{app_id}/withdraw",
            headers={"Authorization": f"Bearer {bearer_i}"}), range(10)))
    withdraw_ok = sum(code == 200 for code, _, _ in withdrawals)
    withdraw_conflicts = sum(code == 409 for code, _, _ in withdrawals)
    require(withdraw_ok == 1 and withdraw_conflicts == 9,
            f"Withdrawal race failed: HTTP statuses {[r[0] for r in withdrawals]}")
    print("    PASS: exactly one withdrawal succeeded")

    # Two Category IV client codes share one PAN. 6 lakh + 5 lakh exceeds 10 lakh.
    print("[3/5] shared-PAN concurrency ...", flush=True)
    shared_pan = make_pan(uuid.uuid4().hex[:10])
    code_a, code_b = f"T4A{suffix}", f"T4B{suffix}"
    create_client(admin_key, code_a, shared_pan, "IV")
    create_client(admin_key, code_b, shared_pan, "IV")
    bearer_a, bearer_b = token(code_a), token(code_b)
    pan_calls = [
        (bearer_a, f"pan-a-{suffix}", [{"series": "S1", "units": 600}]),
        (bearer_b, f"pan-b-{suffix}", [{"series": "S1", "units": 500}]),
    ]
    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
        pan_results = list(pool.map(lambda x: apply(issue, x[0], x[1], x[2]), pan_calls))
    pan_statuses = sorted(r[0] for r in pan_results)
    require(pan_statuses == [201, 409], f"Shared-PAN cap failed: {[(r[0], r[2]) for r in pan_results]}")
    rejected = next(r[2] for r in pan_results if r[0] == 409)
    require(rejected.get("error") == "pan_limit_exceeded",
            f"Expected pan_limit_exceeded, got {rejected}")
    print("    PASS: one accepted, one rejected by shared PAN limit")

    # Reversed order of the same two series must not deadlock or partially commit.
    print("[4/5] reversed multi-series lock-order race ...", flush=True)
    client_m = f"TSTM{suffix}"
    create_client(admin_key, client_m, make_pan(uuid.uuid4().hex[:10]), "I")
    bearer_m = token(client_m)
    multi_series = [
        {"code": "A", "tenor_months": 12, "coupon_bps": 750,
         "frequency": "annual", "cap_units": 1000},
        {"code": "B", "tenor_months": 24, "coupon_bps": 800,
         "frequency": "annual", "cap_units": 1000},
    ]
    issue_m = create_issue(admin_key, f"Multi Series {suffix}",
                           category_i_quota=1000, category_iv_quota=0,
                           series=multi_series)
    jobs = []
    for i in range(12):
        lines = ([{"series": "A", "units": 10}, {"series": "B", "units": 10}]
                 if i % 2 == 0 else
                 [{"series": "B", "units": 10}, {"series": "A", "units": 10}])
        jobs.append((f"multi-{suffix}-{i}", lines))
    started = time.monotonic()
    with concurrent.futures.ThreadPoolExecutor(max_workers=12) as pool:
        multi_results = list(pool.map(lambda x: apply(issue_m, bearer_m, x[0], x[1]), jobs))
    elapsed = time.monotonic() - started
    require(all(r[0] == 201 for r in multi_results),
            f"Multi-series requests failed: {[(r[0], r[2]) for r in multi_results if r[0] != 201]}")
    status, _, state = request("GET", f"/issues/{issue_m}")
    require(status == 200, f"Could not poll multi-series issue: {state}")
    accepted_by_series = {row["code"]: row["accepted_units"] for row in state["series"]}
    require(accepted_by_series == {"A": 120, "B": 120},
            f"Partial/missing multi-series allocations: {accepted_by_series}")
    print(f"    PASS: 12/12 complete, both series reconciled; {elapsed:.2f}s")

    # Close and ensure an application submitted after close is rejected.
    print("[5/5] close then reject new application ...", flush=True)
    status, _, close_body = request("POST", f"/issues/{issue_m}/close",
                                    headers=admin_headers(admin_key))
    require(status == 200, f"Issue close failed: HTTP {status} {close_body}")
    post_close = apply(issue_m, bearer_m, f"after-close-{suffix}",
                       [{"series": "A", "units": 10}])
    require(post_close[0] == 409 and post_close[2].get("error") == "issue_closed",
            f"Post-close application not rejected correctly: {post_close[0]} {post_close[2]}")
    print("    PASS: issue closed; subsequent application rejected")

    # Unknown issue should be a 404 and not an internal error.
    print("[bonus] unknown issue should return 404 ...", flush=True)
    unknown = apply(str(uuid.uuid4()), bearer_m, f"unknown-{suffix}",
                    [{"series": "A", "units": 10}])
    require(unknown[0] == 404 and unknown[2].get("error") == "issue_not_found",
            f"Unknown issue handling failed: HTTP {unknown[0]} {unknown[2]}")
    print("    PASS: unknown issue returns 404")

    print("\nALL CONCURRENCY SMOKE TESTS PASSED")
    print(f"Created test issue: {issue_name} ({issue})")
    print("Note: this is a targeted smoke suite, not the assignment's 20,000-request burst test.")


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        print(f"\nTEST FAILURE: {exc}", file=sys.stderr)
        sys.exit(1)
