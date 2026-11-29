"""LLM streaming load test.

    LLM_BASE_URL=https://api.openai.com/v1 LLM_API_KEY=... LLM_MODEL=... \
        locust -f examples/locustfile.py --headless -u 5 -t 1m

For Anthropic set LLM_PROVIDER=anthropic and a base URL without /v1.
"""

import os

from locust import User, constant, task

from maxoperf_locust_llm import LLMClient


class Chat(User):
    host = os.environ.get("LLM_BASE_URL")
    wait_time = constant(1)

    def on_start(self):
        self.llm = LLMClient(
            self,
            provider=os.environ.get("LLM_PROVIDER", "openai"),
            api_key=os.environ["LLM_API_KEY"],
        )

    @task
    def ask(self):
        self.llm.chat(
            os.environ["LLM_MODEL"],
            [{"role": "user", "content": "Say hello in five words."}],
            name="chat",
        )
