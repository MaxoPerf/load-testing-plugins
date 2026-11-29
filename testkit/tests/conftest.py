import threading
from pathlib import Path

import pytest

from testkit.__main__ import HTTPServer

SPECS = Path(__file__).resolve().parents[2] / "specs"


@pytest.fixture
def http_port():
    server = HTTPServer(("127.0.0.1", 0))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    yield server.server_port
    server.shutdown()
    server.server_close()
