# Contributing

Work starts from an issue.
Open one first, or comment on an existing one, so the approach is agreed before code is written.
Each pull request closes its issue with a `Closes #<n>` line.

## Build and test

You need [mise](https://mise.jdx.dev) and Docker.

```
make setup    # installs the pinned toolchain from mise.toml
make check    # the PR gate: fmt-check, lint, test, build
make fmt      # fixes what fmt-check reports
```

`make test` runs the unit tests and the integration tests.
The integration tests start Prometheus and VictoriaMetrics with Testcontainers.

## Commits

Commit messages follow [Conventional Commits](https://www.conventionalcommits.org/): `<type>[scope]: <description>`, for example `fix(plan): keep the node label of removed interfaces`.
CI checks every commit in a pull request with `make commitlint`.

## Developer Certificate of Origin

All commits must be signed off (`git commit -s`), certifying the [DCO](https://developercertificate.org/).
The `Signed-off-by` trailer must name a human identity: the person responsible for the contribution.

## AI-assisted contributions

AI assistance is welcome.
Commits produced with an AI agent also carry an `Assisted-by: <Agent>:<model>` trailer, for example `Assisted-by: ClaudeCode:claude-opus-5-5`.
The human signer reviews all AI-generated code and remains responsible for its correctness and license compliance.

## License

rrdlift is licensed under AGPL-3.0-or-later.
Every source file starts with the header the existing files use:

```
Copyright <year> Ronny Trommer <ronny@no42.org>
SPDX-License-Identifier: AGPL-3.0-or-later
```

The build files vendored from the ci-standard (`mk/`, the root `Makefile` and `.github/workflows/`) keep their `Apache-2.0` header.
