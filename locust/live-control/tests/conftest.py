from gevent import monkey

# Before anything imports sockets or threading: the HTTP tests call the server from this process.
monkey.patch_all()

import pytest  # noqa: E402

import maxoperf_locust_live_control as mlc  # noqa: E402


@pytest.fixture(autouse=True)
def _fresh_revision_floor():
    mlc._highest_revision[0] = 0
    yield
