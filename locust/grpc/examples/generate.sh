#!/bin/sh
# Generates echo_pb2.py and echo_pb2_grpc.py next to this script (needs grpcio-tools).
set -eu
cd "$(dirname "$0")"
"${PYTHON:-python3}" -m grpc_tools.protoc -I . --python_out=. --grpc_python_out=. echo.proto
