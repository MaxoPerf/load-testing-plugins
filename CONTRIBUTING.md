# Contributing

Pull requests are welcome. No DCO sign-off or CLA is required; contributions are
accepted under the Apache-2.0 license of this repository.

## Build and test

Only Docker and bash are needed. Every build and test runs in a container.

```bash
scripts/test.sh locust/llm      # one plugin: builds the testkit image if missing
scripts/build-testkit.sh        # rebuild the mock server after changing testkit/ or specs/echo.proto
scripts/check-public.sh         # guard run by CI
```

Each plugin directory is independent and owns `test.sh` (all its tests) and
`build.sh <outdir>` (release artifacts). `scripts/lib.sh` documents the testkit
helpers. Behaviour shared between tools is defined in `specs/`; change the spec,
the fixtures and every affected plugin together.

## Releasing

A tag `<tool>-<feature>-v<semver>` (for example `k6-llm-v0.1.0`) builds that plugin and
creates its GitHub release. Push release tags one at a time
(`git push origin <tag>`): GitHub sends no events when more than three tags are pushed
at once, so nothing would be released.

## License

Do not copy GPL, AGPL or source-available code into this repository.
