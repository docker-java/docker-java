# Working on Docker Java

## Build and test

Read [CONTRIBUTING.md](CONTRIBUTING.md) for the project's code and test conventions. Use the Maven wrapper. Docker Java targets Java 8. [GitHub Actions](.github/workflows/ci.yml) runs `./mvnw --no-transfer-progress verify` on JDK 8, 17, and 21 and adds a Docker-over-TCP job on JDK 8. It also tests with old versions of Jackson and HttpClient 5. Separate workflows do a [release dry run](.github/workflows/release-dry-run.yml) and check [compatibility with Testcontainers](docs/testcontainers-compatibility.md).

With [Docker Sandboxes](https://docs.docker.com/ai/sandboxes/) installed, open a shell from the checkout root on your host.

```sh
sbx env run .
```

Choose Claude Code or Codex with the `agent` argument.

```sh
sbx env run --env-arg agent=claude .
sbx env run --env-arg agent=codex .
```

The environment uses OpenJDK 21 and the sandbox's own Docker Engine. Maven still targets Java 8. The sandbox mounts this checkout so edits and build output are visible on the host. Check the toolchain inside the sandbox or in another development environment with JDK 8, 17, or 21 and a reachable Docker Engine.

```sh
java -version
docker version
```

Use a focused test while iterating. The following command runs the restart-policy serialization test with its reactor dependencies.

```sh
./mvnw -pl docker-java -am -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=RestartPolicySerializingTest test
```

For a focused integration check, select the test with `-Dit.test` and run `verify`.

```sh
./mvnw -pl docker-java -am -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=RestartPolicySerializingTest \
  -Dit.test=UpdateContainerCmdIT#updateContainerToDisableRestartPolicy verify
```

Some transport tests access Docker during Maven's `test` phase, even with `-DskipITs`. Record the JDK, Engine, API version, transport, and socket type when reporting an integration failure. Compare failures outside the changed path with the same test on `main`.

The tests in `com.github.dockerjava.guardrails` look for the kinds of bugs that reached users before. When one fails, fix the code instead of adding a line to its list of known problems. See [Guardrails](CONTRIBUTING.md#guardrails).

## Where changes belong

| Module | Responsibility |
| --- | --- |
| `docker-java-api` | Public client interfaces, commands, and Docker API models |
| `docker-java-core` | Client configuration, command implementations, HTTP request mapping, and response handling |
| `docker-java-transport` | `DockerHttpClient` interface and shared socket code |
| `docker-java-transport-*` | HTTP clients for specific libraries, plus a shared test suite in `docker-java-transport-tck` |
| `docker-java` | Legacy `DockerClientBuilder` and most command and model tests |
| `docker-java-bom` | Version alignment for published artifacts |

Put Engine payload changes in the command or model that owns the behavior. A change to a shared API model can alter both create and update requests. Add serialization tests for payload changes and integration tests when behavior depends on the daemon.

## Transports and packaging

When wiring up a client, pass an explicit `DockerHttpClient` to `DockerClientImpl.getInstance`. If you leave transport configuration to `DockerClientBuilder`, it falls back to Jersey. The daemon URI selects the connection type inside the chosen transport. See [the transport guide](docs/transports.md) for the available options.

`docker-java-transport-httpclient5` uses regular Maven dependencies for Apache HttpClient 5. `docker-java-transport-zerodep` packages and relocates the Apache implementation and dependencies. Its `DockerHttpClient` interface comes from the external `docker-java-transport` artifact. Testcontainers Java uses that interface to connect its shaded copy of Docker Java core to zerodep, and exposes `docker-java-api` to users.

For changes to zerodep packaging, run `./mvnw -pl docker-java-transport-zerodep -am -DskipTests package`. Check that Apache classes are relocated under `com.github.dockerjava.zerodep.shaded` in the JAR under the module's `target/`. The `dependency-reduced-pom.xml` next to the module POM should list `docker-java-transport`, JNA, and SLF4J as external dependencies. Run the same command with `install` in place of `package` to exercise the artifacts from a separate Maven project. If you install from the sandbox, run the consumer in the same sandbox so it uses the same local Maven repository.

## Pull requests

Merges are squashed, and the commit messages end up in the message on `main`.

Before a merge, `main` requires all of the following. Administrators can bypass these rules, but agents must not.

- An approval from a code owner (`@docker-java/team`). GitHub doesn't accept an approval from the account that opened the pull request.
- A passing `build (default, 8)` check.
- A branch that is up to date with `main`.

The other checks are not required, but look into a red one before merging. The Testcontainers jobs name the tests that failed, and [their guide](docs/testcontainers-compatibility.md) explains the results.

### Who merges

Whoever pushed the last commit doesn't merge. A maintainer and the agents working for them count as one side. If your side pushed last, leave the merge to another maintainer or their agent. This way, someone else sees the last change, because GitHub keeps an approval when new commits are pushed. Updating the branch from `main` without conflicts doesn't count as a push here.

Agents merge only when the maintainer they work for has allowed it, either for that pull request or as a standing permission.
