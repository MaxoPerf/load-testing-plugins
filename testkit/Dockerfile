# Build from the repository root: scripts/build-testkit.sh
FROM python:3.11-slim
WORKDIR /app
COPY testkit/pyproject.toml ./
COPY testkit/testkit ./testkit
COPY specs/echo.proto ./testkit/echo.proto
RUN pip install --no-cache-dir .
USER nobody
ENTRYPOINT ["python", "-u", "-m", "testkit"]
