# rrdlift

Java 17 CLI (picocli, Maven) that copies OpenNMS RRDtool and JRobin history into Prometheus-compatible backends via remote write.
The README describes the operator workflow: preflight, snapshot-labels, plan, backfill, verify.

## Commands

- `make setup` once, then `make check` before every push.
  CI runs only make targets.
- `make test` runs unit tests (surefire) and integration tests (`*IT.java`, failsafe, needs Docker).
- One unit test: `./mvnw test -Dtest=PlannerTest`.
  One integration test: `./mvnw test-compile failsafe:integration-test failsafe:verify -Dit.test=PrometheusIT`.
- `make fmt` fixes what `make fmt-check` reports.
- `make fuzz` runs Jazzer against the native RRD reader for five minutes.
  `make test` only replays the saved inputs of `NativeRrdtoolReaderFuzzTest`.

## Architecture

Packages under `src/main/java/org/no42/rrdlift`, in data-flow order:

- `rrd`: reads RRDtool files natively and JRobin files through the jrobin library into one `RrdFile` model.
- `repo`: walks `share/rrd` in every storeByForeignSource and storeByGroup layout and yields resourceIds.
- `opennms`, `labels`: the OpenNMS REST client, meta-tag config and the label sanitizers copied from the remote-write plugin.
- `plan`: matches each data source to a live series and classifies it (`MATCHED`, `PENDING`, `ORPHAN_COMPLETE`, ...).
- `samples`, `backfill`: turn archives into samples and write them with checkpoints and a rate limit.
- `prom`: remote-write encoder and query client.
  `verify`, `preflight`, `report`: checks and reports.
- `cli`: one picocli command per subcommand.

## Gotchas

- Backfilled series must carry exactly the labels the live plugin writes.
  `labels/SanitizersTest` pins our sanitizer copy against the plugin jar (test scope).
  Change both together.
- Counters are written as synthetic raw counters.
  RRDtool wraps 32-bit counters at 2^32 - 1, and rrdlift reproduces that on purpose.
- RRD fixtures under `src/test/resources/fixtures/{aarch64,x86_64}` come from `make fixtures`.
  The `layouts/` trees were cut from a real Horizon lab (see their README).
  Never edit the binary files by hand.
- `docs/` is local only and ignored by git.
  Do not put documentation there that the repo needs.
- `mk/*.mk` are vendored from the ci-standard skill.
  Repo-specific recipes go below the `include` line of the root `Makefile`.

## Comments & Documentation
- Do NOT write comments that narrate *what* the code does (e.g., `// increment counter`, `# fetch user`).
  Let clear naming carry the intent.
- DO write brief comments explaining *why* non-obvious decisions exist (API quirks, race conditions, regulatory rules, performance trade-offs).
- Preserve all linter/compiler directives (`eslint-disable`, `type: ignore`, `@ts-expect-error`) and license headers.
- Update or delete adjacent comments whenever you modify the code they describe.
