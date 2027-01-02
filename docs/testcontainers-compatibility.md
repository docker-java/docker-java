# Testcontainers compatibility

The optional **Testcontainers compatibility** workflow runs on a daily schedule, via manual dispatch, and on relevant pull requests and `main` pushes. It runs two independent checks against the latest stable Testcontainers Java release and its default branch (`main`). Both run `:testcontainers:test` and `:testcontainers:jarFileTest`, leaving lint, doc, and API-compat tasks out of scope. Existing required checks are unchanged. Each run writes a GitHub Actions job summary and uploads `tc-compat-release` and `tc-compat-main` artifacts.

## How candidate vs. control works

- **Candidate**: `build-docker-java.sh` exports the exact committed `HEAD` as `0.0.0-tccompat.<sha12>`, builds it into an isolated Maven repo while skipping Maven tests, and writes a SHA-256 manifest. A Gradle init script routes all `com.github.docker-java` modules and platforms, including shaded configurations, exclusively to that repo before project evaluation. Missing artifacts fail resolution.
- **Control (baseline)**: Runs on the same Testcontainers commit, JDK, Docker daemon, and runner using the published Docker Java BOM version extracted from Testcontainers' core build file. Unrecognized wiring fails closed.
- **Isolation**: `CI` is unset for Gradle to disable upstream test retries, and `--no-build-cache` is passed to expose flakes.
- **Skipped tests**: `CI=true` is set for the test processes, so Testcontainers skips its Docker Model Runner tests as it does in its own CI. `JarFileShadingTest.testMetaInf` is excluded for Testcontainers 2.0.5 only, because that version rejects the `META-INF/LICENSE.md` added by Bouncy Castle 1.86 and newer. `GenericContainerTest.shouldReportOOMAfterWait` is excluded for Testcontainers 2.0.5 and main at `e3838fdf` only, because Docker on cgroup v2 sometimes doesn't report the out-of-memory kill it waits for, whichever client is used. The four test classes based on `BaseComposeTest` are excluded for Testcontainers 2.0.5 only, because their check for leftover networks can fail when other tests run in parallel. All of this applies to the candidate and the control.

## Artifact and shaded-core verification

`verify_provenance.py` inspects six Gradle configurations, resolved artifacts, and Test task classpaths:

- Candidate jars and hashes must match the Maven manifest. Classpath jars must match resolved artifacts with no duplicates, and external API/transport jars must be on the main Test classpath.
- Baseline artifacts must resolve outside the candidate repo at the pinned BOM version.
- The shadow jar's relocated core class-name set must equal the selected core jar's set, with no unrelocated Docker Java classes (`jarFileTest` inspects the shadow jar directly).
- Missing provenance outputs or shadow output fail verification, including after compilation or bootstrap failures.

## Run locally

Requires Linux, JDK 17, Python 3, Git, curl, GNU `timeout`, `tar`, and a reachable Docker daemon (no credentials). Run from the Docker Java repository root and commit your changes before running, because `build-docker-java.sh` exports `HEAD`. Keep outputs outside this repo, since scripts refuse to reuse existing build or side directories.

```bash
export JAVA_HOME=/path/to/jdk17
export PATH="$JAVA_HOME/bin:$PATH"
helper="$PWD/.github/testcontainers-compat"
work=$(mktemp -d)
target=release
suite="$work/suite-$target"
analysis="$work/analysis-$target"
"$helper/resolve-tc-refs.sh" "$work/refs"
"$helper/build-docker-java.sh" "$work/build"
export CANDIDATE_JSON="$work/build/candidate.json"
export GRADLE_USER_HOME="$work/gradle-home"
export TC_EXPECTED_SHA=$(python3 -I -c 'import json,sys; print(json.load(open(sys.argv[1]))[sys.argv[2]+"_sha"])' "$work/refs/refs.json" "$target")
git clone https://github.com/testcontainers/testcontainers-java "$work/tc"
git -C "$work/tc" checkout --detach "$TC_EXPECTED_SHA"
cand_rc=0
"$helper/run-tc-suite.sh" candidate "$work/tc" "$suite" || cand_rc=$?
base_rc=0
"$helper/run-tc-suite.sh" baseline "$work/tc" "$suite" || base_rc=$?
for mode in candidate baseline; do
  dest="$suite/$mode"
  mkdir -p "$dest"
  shadow=""
  if [ -d "$dest/shadow" ]; then
    shadow=$(find "$dest/shadow" -name 'testcontainers*.jar' ! -name '*sources*' ! -name '*javadoc*' -print -quit)
  fi
  baseline_version=""
  if [ -f "$dest/baseline-version.txt" ]; then
    baseline_version=$(cat "$dest/baseline-version.txt")
  fi
  verify_rc=0
  python3 -I "$helper/verify_provenance.py" --mode "$mode" \
    --candidate-json "$CANDIDATE_JSON" --provenance-dir "$dest" \
    --shadow-jar "$shadow" --baseline-version "$baseline_version" \
    > "$dest/verification.log" 2>&1 || verify_rc=$?
  echo "$mode verification exit: $verify_rc"
done
echo "initial suite exits: candidate=$cand_rc baseline=$base_rc"
python3 -I "$helper/analyze.py" --target "$target" \
  --candidate-dir "$suite/candidate" --baseline-dir "$suite/baseline" \
  --refs "$work/refs/refs.json" --candidate-json "$CANDIDATE_JSON" --out "$analysis"
```

- The comparison writes `diagnostic.md` and `evidence.json` under `$analysis`. Each side writes `gradle.log` and `verification.log` under `$suite`.
- The local recipe runs the initial comparison. Candidate-only failures stay `inconclusive`. Actions can rerun up to 25 matching tests once per side to confirm the difference.
- To repeat for upstream main, run the snippet with `target=main`.
- **Options**: Pass a file of Gradle `--tests` patterns (one per line) as the fourth argument to `run-tc-suite.sh` (`jarFileTest` stays unfiltered). Export `TC_TIMEOUT_SECONDS` (default `3000`, max `3600`) to bound each side.

## Results, categories, and next steps

Analysis writes `diagnostic.md` (reproduction steps, trimmed failures, evidence link) and `evidence.json` (`tc-compat-evidence/v1`), accompanied by JUnit XML, Gradle logs, classpaths, resolved artifacts, and shadow jars. `evidence.json` records refs/SHAs, environment, per-side outcomes, provenance status, confirming reruns (up to 25 failing method patterns rerun once per side), category, and a SHA-256 fingerprint normalized across IDs, ports, timestamps, paths, and SHAs.

The job is green for `passed` and `tc-upstream-baseline`. The latter adds a warning to the run that names the failed tests. Every other category is red, and so is a run that has container-launch exec-format errors, fails provenance verification, or does not finish its analysis. Candidate-only failures stay red even if they pass in the confirming rerun, because it runs only those tests, and a race may need the load of the full suite. The error then says that they did not reproduce. These categories describe the evidence:

- `passed`: Complete, verified green candidate suite with no candidate failures.
- `environment`: Docker, bootstrap, network, or toolchain failure/timeout before tests run, or shared container-launch exec-format errors.
- `docker-java-regression`: Verified full runs where candidate-only failures passed on baseline, and in the confirming reruns candidate fails again and control passes again.
- `tc-upstream-baseline`: Verified candidate failures are a subset of completed baseline failures (shared failure only).
- `inconclusive`: Ambiguous or incomplete outcomes, including missing, incomplete, or unverified control, unreproduced or mixed deltas, ambiguous repeated JUnit IDs, or candidate-only compile errors.

Read `diagnostic.md` first (the full diagnostic is available in the Actions job summary and uploaded artifact), then inspect `verification.log`, `gradle.log`, and `evidence.json`. Warning/error annotations in the job output name the failed tests. Use the failure fingerprint to match repeated results when drafting an issue for review.
