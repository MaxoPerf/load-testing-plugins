"""Against the shared mock server. TESTKIT_URL and WHEEL_DIR are set by test.sh."""

import csv
import os
import subprocess
import sys
import venv
import zipfile
from pathlib import Path

import pytest
from conftest import FIXTURE_MODELS, PROVIDERS, fixture, summary

from maxoperf_locust_llm import LLMClient

KEY = "sk-sentinel-integration"
MESSAGES = [{"role": "user", "content": "hi"}]
EXAMPLE = Path(__file__).resolve().parents[1] / "examples" / "locustfile.py"


def base(provider):
    url = os.environ["TESTKIT_URL"]
    return f"{url}/openai/v1" if provider == "openai" else f"{url}/anthropic"


@pytest.mark.parametrize("model", FIXTURE_MODELS)
@pytest.mark.parametrize("provider", PROVIDERS)
def test_scenarios_equal_fixtures(events, provider, model):
    llm = LLMClient(events, provider=provider, api_key=KEY, base_url=base(provider))
    result = llm.chat(model, MESSAGES)
    assert summary(result) == fixture(provider, model)[1]
    if model == "mock-ok":
        assert 150 <= result.ttft_ms <= 600
        assert 25 <= result.inter_token_latency_ms <= 120


@pytest.mark.parametrize("provider", PROVIDERS)
def test_http_500_and_hang(events, provider):
    llm = LLMClient(events, provider=provider, api_key=KEY, base_url=base(provider), timeout=1)
    result = llm.chat("mock-http-500", MESSAGES)
    assert (result.error_code, result.status_code) == ("http_500", 500)
    result = llm.chat("mock-hang", MESSAGES)
    assert (result.error_code, result.status_code) == ("timeout", 200)
    assert 900 <= result.duration_ms < 3000


LOCUSTFILE = """
from locust import User, constant, task
from maxoperf_locust_llm import LLMClient

class Chat(User):
    wait_time = constant(0.1)

    def on_start(self):
        self.llm = LLMClient(self, provider="openai", api_key="%s")

    @task
    def ask(self):
        self.llm.chat("mock-ok", [{"role": "user", "content": "hi"}], name="chat")

    @task
    def fail(self):
        self.llm.chat("mock-http-500", [{"role": "user", "content": "hi"}], name="broken")
""" % KEY


def test_real_locust_process(tmp_path):
    (tmp_path / "locustfile.py").write_text(LOCUSTFILE)
    run = subprocess.run(
        [sys.executable, "-m", "locust", "-f", "locustfile.py", "--headless", "-u", "20", "-r", "20",
         "-t", "6s", "--host", base("openai"), "--csv", "out", "--loglevel", "DEBUG",
         "--exit-code-on-error", "0"],
        cwd=tmp_path, env={**os.environ, "MAXOPERF_LLM_TTFT_ROW": "1"},
        capture_output=True, text=True, timeout=60,
    )
    assert run.returncode == 0, run.stderr[-3000:]
    with open(tmp_path / "out_stats.csv") as f:
        rows = {(r["Type"], r["Name"]): r for r in csv.DictReader(f)}
    chat, ttft = rows["LLM", "chat"], rows["LLM", "chat [ttft]"]
    assert int(chat["Request Count"]) >= 100 and chat["Failure Count"] == "0"
    # Users stopped mid-call record nothing, so every recorded success has its TTFT row.
    assert ttft["Request Count"] == chat["Request Count"]
    assert 150 <= float(ttft["Median Response Time"]) <= 600
    assert float(chat["Median Response Time"]) >= 350
    assert ("LLM", "broken [ttft]") not in rows
    with open(tmp_path / "out_failures.csv") as f:
        errors = {(r["Method"], r["Name"], r["Error"]) for r in csv.DictReader(f)}
    assert errors == {("LLM", "broken", "http_500")}
    output = run.stdout + run.stderr + "".join(p.read_text() for p in tmp_path.glob("out*"))
    assert KEY not in output


def test_built_wheel_and_example(tmp_path):
    (wheel,) = Path(os.environ["WHEEL_DIR"]).glob("*.whl")
    names = zipfile.ZipFile(wheel).namelist()
    dist = "maxoperf_locust_llm-0.1.0.dist-info/"
    assert {n for n in names if not n.startswith(dist)} == {
        f"maxoperf_locust_llm/{n}.py" for n in ("__init__", "_client", "_parser")
    }
    assert dist + "licenses/LICENSE" in names

    venv.create(tmp_path / "venv", with_pip=True)
    bin_dir = tmp_path / "venv" / "bin"
    subprocess.run([bin_dir / "pip", "install", "-q", wheel], check=True, timeout=100)
    for provider in PROVIDERS:
        run = subprocess.run(
            [bin_dir / "locust", "-f", EXAMPLE, "--headless", "-u", "1", "-t", "3s"],
            env={**os.environ, "LLM_PROVIDER": provider, "LLM_BASE_URL": base(provider),
                 "LLM_API_KEY": KEY, "LLM_MODEL": "mock-ok"},
            capture_output=True, text=True, timeout=60,
        )
        assert run.returncode == 0, run.stderr[-3000:]
        assert "LLM" in run.stdout + run.stderr
        assert KEY not in run.stdout + run.stderr
