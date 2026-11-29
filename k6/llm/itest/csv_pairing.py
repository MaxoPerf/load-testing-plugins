"""Usage: csv_pairing.py <k6 results.csv>

Checks the CSV of `llm_test.js` (MODE=pairing): every LLM request is one contiguous block of the five
http_* rows with identical columns apart from the metric name and value, so the n-th row of each
metric belongs to the n-th request, and every request got its own numbers.
"""

import csv
import sys
from collections import Counter

BLOCK = ("http_reqs", "http_req_duration", "http_req_connecting", "http_req_tls_handshaking",
         "http_req_waiting")


def same_request(row):
    columns = {k: v for k, v in row.items() if k not in ("metric_name", "metric_value")}
    # k6 writes the extra tags of each row in random order.
    columns["extra_tags"] = sorted(columns["extra_tags"].split("&"))
    return columns


def main(path):
    with open(path, newline="") as f:
        rows = list(csv.DictReader(f))
    # The extension's rows carry the provider tag; the native k6/http rows do not.
    llm = [i for i, row in enumerate(rows)
           if row["metric_name"] in BLOCK and "provider=" in row["extra_tags"]]

    requests = []
    for n, start in enumerate(llm[::len(BLOCK)]):
        indexes = llm[n * len(BLOCK):(n + 1) * len(BLOCK)]
        assert indexes == list(range(start, start + len(BLOCK))), f"block at row {start} is not contiguous"
        block = [rows[i] for i in indexes]
        assert tuple(r["metric_name"] for r in block) == BLOCK, f"wrong rows at {start}"
        assert all(same_request(r) == same_request(block[0]) for r in block), f"tags differ at {start}"
        values = {r["metric_name"]: float(r["metric_value"]) for r in block}
        assert values["http_reqs"] == 1, values
        requests.append((block[0], values))

    # 4 VUs x 3 iterations. name: (status, error)
    expected = {
        "llm-ok": ("200", ""),
        "llm-500": ("500", "http_500"),
        "llm-truncated": ("200", "stream_truncated"),
        "chat__comma_": ("200", ""),
        "llm-ttft": ("200", ""),
        "llm-ttft [ttft]": ("200", ""),
    }
    names = Counter(row["name"] for row, _ in requests)
    assert names == {name: 12 for name in expected}, names
    for row, values in requests:
        name = row["name"]
        assert (row["status"], row["error"]) == expected[name], (name, row)
        duration, waiting = values["http_req_duration"], values["http_req_waiting"]
        assert duration > 0, (name, values)
        if name in ("llm-ok", "chat__comma_", "llm-ttft"):
            # milliseconds: first token after 200, the last one 200 later
            assert 180 <= waiting < duration and duration >= 380, (name, values)
        elif name == "llm-ttft [ttft]":
            assert duration == waiting and 180 <= duration < 380, (name, values)
            assert values["http_req_connecting"] == 0, (name, values)
        else:
            assert waiting == 0, (name, values)
    # New connections at least once per VU: the connect column must have reached some request.
    assert any(values["http_req_connecting"] > 0 for _, values in requests)

    # Native requests are in the same file; every request of either kind has one row of each metric.
    totals = Counter((r["name"], r["metric_name"]) for r in rows if r["metric_name"] in BLOCK)
    for (name, metric), count in totals.items():
        assert count == totals[name, "http_reqs"], (name, metric, count)
    assert sum(r["metric_name"] == "http_reqs" for r in rows) > len(requests), "no native request"
    print("csv pairing ok:", len(requests), "LLM requests")


if __name__ == "__main__":
    main(sys.argv[1])
