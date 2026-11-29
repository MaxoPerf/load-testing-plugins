"""python -m testkit: HTTP (LLM + OAuth2) and gRPC mock server."""

import argparse
import json
import signal
import sys
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit

from . import certs, grpc_echo, llm
from .oauth import OAuth

MAX_BODY = 1 << 20
LLM_ROUTES = {"/openai/v1/chat/completions": "openai", "/anthropic/v1/messages": "anthropic"}


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    disable_nagle_algorithm = True  # every stream event leaves at once

    def log_message(self, *args):
        pass  # never log requests: they carry (fake) credentials and tokens

    def send(self, status, headers, body):
        self.send_response(status)
        for name, value in headers:
            self.send_header(name, value)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def send_json(self, status, body):
        self.send(status, [("Content-Type", "application/json")], body)

    def do_GET(self):
        self.route()

    def do_POST(self):
        self.route()

    def route(self):
        start = time.monotonic()
        length = self.headers.get("Content-Length", "0")
        if (not length.isdigit() or int(length) > MAX_BODY
                or "Transfer-Encoding" in self.headers):
            self.close_connection = True
            return self.send_json(413, b'{"error":"unsupported_request_body"}')
        body = self.rfile.read(int(length))
        url = urlsplit(self.path)
        provider = LLM_ROUTES.get(url.path)
        if provider and self.command == "POST":
            return self.stream(provider, body, start)
        reply = self.server.oauth.handle(self.command, url.path, url.query, self.headers, body)
        if reply is None:
            return self.send_json(404, b'{"error":"not_found"}')
        self.send(*reply)

    def stream(self, provider, body, start):
        try:
            model = json.loads(body)["model"]
        except (ValueError, KeyError, TypeError):
            return self.send_json(400, b'{"error":{"message":"body must be JSON with a model"}}')
        if model not in llm.MODELS:
            return self.send_json(404, b'{"error":{"message":"unknown mock model"}}')
        if model == "mock-http-500":
            return self.send_json(500, llm.error_500(provider))
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Transfer-Encoding", "chunked")
        self.end_headers()
        if model == "mock-hang":
            time.sleep(llm.HANG_S)
            self.close_connection = True
            return
        frames, complete = llm.script(provider, model)
        for due, frame in frames:
            time.sleep(max(0.0, start + due - time.monotonic()))
            self.wfile.write(b"%x\r\n%s\r\n" % (len(frame), frame))
        if complete:
            self.wfile.write(b"0\r\n\r\n")
        else:
            self.close_connection = True


class HTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 256

    def __init__(self, address):
        super().__init__(address, Handler)
        self.oauth = OAuth()

    def handle_error(self, request, client_address):
        if not isinstance(sys.exc_info()[1], ConnectionError):  # clients may hang up mid-stream
            super().handle_error(request, client_address)


def main(argv=None):
    parser = argparse.ArgumentParser(prog="python -m testkit")
    parser.add_argument("--host", default="127.0.0.1", help="bind address (loopback by default)")
    parser.add_argument("--http-port", type=int, default=8080)
    parser.add_argument("--grpc-port", type=int, default=50051)
    parser.add_argument("--grpc-tls-port", type=int, default=50052)
    parser.add_argument("--grpc-mtls-port", type=int, default=50053)
    parser.add_argument("--cert-dir", help="where to write certificates (default: new temp dir)")
    args = parser.parse_args(argv)
    cert_dir = args.cert_dir or tempfile.mkdtemp(prefix="testkit-certs-")

    certs.generate(cert_dir)
    http = HTTPServer((args.host, args.http_port))
    grpc_server, ports = grpc_echo.serve(
        args.host, args.grpc_port, args.grpc_tls_port, args.grpc_mtls_port, cert_dir)
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
    threading.Thread(target=http.serve_forever, daemon=True).start()
    print(json.dumps({"ready": True, "httpPort": http.server_port, "grpcPort": ports[0],
                      "grpcTlsPort": ports[1], "grpcMtlsPort": ports[2], "certDir": cert_dir}),
          flush=True)
    try:
        grpc_server.wait_for_termination()
    finally:
        grpc_server.stop(0)


if __name__ == "__main__":
    main()
