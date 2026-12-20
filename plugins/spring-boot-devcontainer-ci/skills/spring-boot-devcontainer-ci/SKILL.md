---
name: spring-boot-devcontainer-ci
description: Set up a Podman/devpod-ready devcontainer and a dind-free GitLab CI pipeline (services-based Postgres, custom-registry mirroring) for a Spring Boot 3.x/4.x Maven or Gradle project. Use when asked to add a devcontainer, containerize local dev with devpod/Podman, or configure GitLab CI without Docker-in-Docker for a Spring Boot repo.
---

# Spring Boot devcontainer + dind-free GitLab CI

Generic playbook for making a Spring Boot 3.x/4.x project (Maven or Gradle)
ready for a containerized dev environment (devpod/devcontainers on Podman or
Docker Desktop) with images routed through a private/mirror registry, and for
running the same test suite in GitLab CI **without Docker-in-Docker**, using
GitLab's `services:` keyword instead. Not tied to any specific project — the
templates below are the generalization of a concrete implementation done for
a Kotlin/Gradle Spring Boot 4 project; read the target project's own files
first and adapt.

The core trick this whole setup depends on: Spring Boot's relaxed env-var
binding (`SPRING_DATASOURCE_URL`/`USERNAME`/`PASSWORD`) overrides
`application.yaml`/`.properties` at higher precedence. If the project wires
up its test database via the TestContainers `jdbc:tc:` JDBC URL convention
(no explicit `@Testcontainers`/`@Container`/`@DynamicPropertySource` code),
you can substitute a GitLab CI `services:` Postgres container for local
TestContainers with **zero code changes** — just override those three env
vars in the CI job.

## 0. Orient yourself first

Check what already exists before writing anything — never blind-overwrite:

- `.devcontainer/devcontainer.json` — if present, show the user the diff
  before replacing it.
- `.gitlab-ci.yml` — if present, ask before replacing; if it has other jobs,
  add a test job rather than clobbering the whole file.
- `README.md` — look for existing `## Dev Containers` / `## GitLab CI`
  headings and offer to replace their content rather than duplicating.

## 1. Detect the build tool

- `pom.xml` at root → **Maven** (`./mvnw`, or `mvn` with a warning if no
  wrapper is committed).
- `build.gradle` or `build.gradle.kts` at root → **Gradle** (`./gradlew`, or
  `gradle` with a warning if no wrapper is committed).
- Both present → stop and ask the user which is authoritative.

## 2. Detect the Spring Boot version

- Gradle: grep `id("org.springframework.boot") version "X.Y.Z"` (Kotlin DSL)
  or `id 'org.springframework.boot' version 'X.Y.Z'` (Groovy DSL).
- Maven: grep the `<parent>` block for `spring-boot-starter-parent`'s
  `<version>`, or a `<spring-boot.version>` property if using the BOM
  without the parent POM.
- Use this only to (a) confirm the project is in the 3.x/4.x range this skill
  targets, and (b) decide the docker-compose footnote below — no other
  version branching is needed (see §6).

## 3. Detect the declared Java version — never hardcode it

- Gradle: `JavaLanguageVersion.of(N)` inside `java { toolchain { ... } }`, or
  `sourceCompatibility`/`targetCompatibility`.
- Maven: `<java.version>` or `<maven.compiler.release>` property.
- If you can't find it, **ask the user** rather than assuming a version tied
  to the Spring Boot major version — Boot 3 and 4 both only require Java 17+
  as a floor, and real projects commonly run newer LTS/non-LTS versions on
  top of that floor.

## 4. Locate the test datasource config

Both Maven and Gradle projects use the standard `src/test/resources` source
layout, so the same search works for either:

```bash
find src/test -path '*/resources/application*.y*ml' -o -path '*/resources/application*.properties'
```

(For Maven multi-module reactors, repeat per module.) Grep the candidates for
`jdbc:tc:`. If found, this is the file/line whose datasource URL the CI job
will override via env vars — no code changes needed.

If **no** `jdbc:tc:` match is found, search instead for
`@Testcontainers`/`@Container`/`@ServiceConnection`/`@DynamicPropertySource`.
If the project uses one of those instead of the JDBC-URL trick, **tell the
user** that the env-var-override approach for GitLab `services:` may require
code changes (e.g. removing an explicit `@Container` Postgres and relying on
`SPRING_DATASOURCE_URL` instead, or adding a `@DynamicPropertySource` that
reads it) — don't silently assume the zero-code-change path applies.

## 5. Parse the DB image tag

If a `jdbc:tc:postgresql:<TAG>:///...` URL was found, extract `<TAG>` via
regex (`jdbc:tc:postgresql:([^:]+):`) and reuse it for both
`references/devcontainer.json.tmpl`'s implicit local pull (no action needed,
TestContainers handles that itself) and the `services:` Postgres image tag in
the rendered `.gitlab-ci.yml`, so CI and local dev use the identical Postgres
version. Don't ask the user for a version if you can derive it this way.

## 6. Spring Boot 3 vs 4 deltas

| Concern | Boot 3.x | Boot 4.x | Skill impact |
|---|---|---|---|
| `spring-boot-docker-compose` starter | available from 3.1+ | available | Not added by this skill either way (out of scope — local dev uses TestContainers, CI uses `services:`). Only relevant if the user separately asks for a `compose.yaml`-based local Postgres. |
| Java floor | 17+ | 17+ | Always detect/ask (§3) — never assume a version from the Boot major version. |
| `jdbc:tc:` JDBC URL + relaxed env-var binding precedence | same | same | No version-conditional logic needed. |
| Jakarta namespace | assumed | assumed | Not skill-relevant. |

In short: almost nothing here is actually version-conditional. §2's detection
exists mainly to confirm the project is in-scope and to inform the
docker-compose footnote.

## 7. Ask the user for the remaining unknowns (once, up front)

- **Registry hostname** — or keep the literal `REGISTRY_HOST` placeholder if
  unknown yet (document the substitution step in the README snippet either
  way).
- **Target local runtime**: Podman or Docker Desktop — changes the
  devcontainer socket mount source.
- **Is Podman restricted to bridge networking?** (no `--network=host` —
  common in locked-down dev environments). If yes, the rendered
  `containerEnv` needs `TESTCONTAINERS_HOST_OVERRIDE: "host.containers.internal"`
  — without it, TestContainers running inside the devcontainer can't reach
  sibling containers it spawns via the mounted socket, because `localhost`
  inside a bridge-networked sibling container doesn't resolve to the Podman
  host. Docker Desktop targets don't need this override. If the user isn't
  sure, default to including it when the target is Podman — it's a no-op if
  bridge-mode restriction turns out not to apply.

## 8. Render the templates

Read the relevant file(s) under `references/` and substitute placeholders,
then write the result into the target project. Reference files:

- `references/devcontainer.json.tmpl` → `.devcontainer/devcontainer.json`
- `references/registries.conf.example.tmpl` → `.devcontainer/registries.conf.example`
  (Podman targets only — skip for Docker-Desktop-only targets, since Docker
  Desktop has its own registry-mirror UI/config instead)
- `references/gitlab-ci-gradle.yml.tmpl` or `references/gitlab-ci-maven.yml.tmpl`
  (pick based on §1) → `.gitlab-ci.yml`
- `references/readme-snippet.md.tmpl` → merge into the project's `README.md`
  (replace existing `## Dev Containers`/`## GitLab CI`/`## Registry placeholder`
  sections if present, per §0)

Placeholders used across the templates:

| Placeholder | Source | Example |
|---|---|---|
| `{{PROJECT_NAME}}` | Gradle `rootProject.name` / Maven `<artifactId>` | `spring-boot-4` |
| `{{JAVA_VERSION}}` | §3 | `25` |
| `{{DB_IMAGE_TAG}}` | §5 (or ask if undetectable) | `16-alpine` |
| `{{BUILD_CMD}}` | §1 | `./gradlew` / `./mvnw` |
| `{{SOCKET_SOURCE}}` | §7 | `${localEnv:XDG_RUNTIME_DIR}/podman/podman.sock` (Podman) or `/var/run/docker.sock` (Docker Desktop) |
| `{{TESTCONTAINERS_HOST_OVERRIDE_LINE}}` | §7 | present only for bridge-restricted Podman, otherwise omitted entirely (not just left empty — remove the whole JSON line) |
| `REGISTRY_HOST` | §7 | left as a **literal** token if the user doesn't have a real hostname yet |

Never invent a parallel design here — these templates are a direct
generalization of a concrete implementation; if something doesn't fit a
project's specifics, adapt the rendered output, don't restructure the
approach.

## 9. Verify

- Run the project's own test command (`{{BUILD_CMD}} test`) locally —
  confirm it's unaffected by the new files (still uses TestContainers as
  before).
- Validate `.devcontainer/devcontainer.json` is well-formed JSON.
- Validate `.gitlab-ci.yml` syntax (`glab ci lint` if the repo has a GitLab
  remote and `glab` is available, otherwise careful manual review — most
  environments won't have runner access to do a live pipeline run).
- If devpod is installed: `devpod up . --provider podman` (will fail at the
  image pull if `REGISTRY_HOST` is still a placeholder — expected until the
  user fills in a real registry).
