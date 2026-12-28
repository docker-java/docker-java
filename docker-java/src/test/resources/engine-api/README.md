# Docker Engine API fixture

`engine-api.yaml` comes from [Moby's v1.57.yaml](https://github.com/moby/moby/blob/5945512317a86069e2fd34ef3c1eadfbb437d33c/api/docs/v1.57.yaml).
We shortened three example `UnlockKey` values to `SWMKEY-1-example` to avoid secret scanning alerts.

When updating the fixture, copy the versioned YAML from a pinned Moby commit and shorten the three example unlock-key lines. Record the source version, commit link, local modifications to `engine-api.yaml` and applicable notices in this README.

From the repository root with Java 8, run the command guardrail tests using the Maven wrapper (`./mvnw`):

```sh
./mvnw -pl docker-java -am -Dsurefire.failIfNoSpecifiedTests=false -Dtest=CommandGuardrailTest test
```

Review any failures against the test API version, currently 1.44, before changing intended differences in `docker-java/src/test/resources/guardrails`.

Moby distributes the [API under Apache License 2.0](https://github.com/moby/moby/blob/5945512317a86069e2fd34ef3c1eadfbb437d33c/LICENSE).
See the [license text](../../../../../LICENSE) and the applicable attribution from [Moby's NOTICE](https://github.com/moby/moby/blob/5945512317a86069e2fd34ef3c1eadfbb437d33c/NOTICE).

> Docker<br>
> Copyright 2012-2017 Docker, Inc.
>
> This product includes software developed at Docker, Inc. (https://www.docker.com).
