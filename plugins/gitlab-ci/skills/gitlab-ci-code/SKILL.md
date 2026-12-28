---
name: gitlab-ci-code
description: Write and review GitLab CI/CD pipelines for Java and Kotlin projects on self-managed GitLab 17.x and 18.x with Kubernetes and shell runners - the simplest feature for each need (stages before needs, rules, extends, include with inputs before components), branch or merge request pipelines, Maven and Gradle jobs with caches and test reports, services and JVM memory on Kubernetes. Use when adding, changing or reviewing a .gitlab-ci.yml, or when a pipeline runs twice, runs nothing, loses its cache or passes when it should fail. To test a pipeline before and after the push, use gitlab-ci-test.
---

# Write GitLab CI/CD pipelines

**Most mistakes in a pipeline give no error: a second pipeline, a cache that is never read, a variable that is empty,
a service that is not there yet.** Pick the simplest feature that does the job, read `references/pitfalls.md` before
the first change, and test the result with gitlab-ci-test. The jobs are in `references/patterns.md`; what changes on
Kubernetes and shell runners is in `references/executors.md`.

## Rules

- **The simplest feature that works**, from the table in step 2. Every keyword more is one more thing to test.
- **Logic in the build, not in YAML:** a job calls `./mvnw verify` or `./gradlew build`, or a script under `ci/`
  that runs on a laptop too. YAML only says when, where and with what.
- **`rules`, never `only` and `except`:** they cannot be mixed in one job, and `rules` is what GitLab develops.
- **One kind of pipeline per push:** branch pipelines, or merge request pipelines with `workflow:rules`, never both.
- **Every cache path and artifact path inside `$CI_PROJECT_DIR`:** a path outside it is dropped with a warning only.
- **Quote values in `variables`:** `1.10` becomes `1.1` and `yes` becomes `true`.
- **No secret in `.gitlab-ci.yml`:** a masked, protected CI/CD variable, and know that it is empty on unprotected
  branches.

## 1. Find the state

| What | Where |
|---|---|
| GitLab version | `glab api version`, or `/help` in the browser: features below say since which version |
| Runner executors | The runner list of the project, **Settings > CI/CD > Runners**, and their tags: Kubernetes, shell, Docker |
| Distributed cache | A job log of a job with `cache:`: `No URL provided, cache will not be uploaded to shared cache server` means none |
| Configuration file | `.gitlab-ci.yml`, or another path in **Settings > CI/CD > General pipelines** |
| Shared configuration | `include:` with `project:`, `component:`, `template:` or `remote:`; who owns those projects |
| Build | Maven or Gradle and the wrapper: see the maven and gradle skills for the build itself |

## 2. Choose the simplest feature

| Need | Simplest | Take more only when | Since |
|---|---|---|---|
| Jobs in order | `stages` (default `build`, `test`, `deploy`) | `needs` when a job can start before its stage and that saves minutes; `needs: []` starts at once | |
| A job only sometimes | `rules: - if:` on the job | `workflow:rules` when it holds for the whole pipeline | |
| Pipelines for merge requests | None: branch pipelines show their status on the merge request too | Merge request pipelines when a job needs `CI_MERGE_REQUEST_*`, or merged results; then the `workflow` of `references/patterns.md` | |
| A job when some files changed | `rules: - changes:` with `compare_to: refs/heads/main` | Child pipelines per module when the configuration grows too big for one file | |
| The same job parts twice in one file | A hidden job `.name` and `extends` | `!reference [.name, script]` for one list; YAML anchors only inside one file | |
| Parts in several files of one project | `include: local` | | |
| Parts shared by projects | `include: project` with `ref:` a tag and `spec:inputs` | CI/CD components and the catalog when many teams need versions and docs | 17.0 |
| A value for a run started by hand | `spec:inputs` in `.gitlab-ci.yml`, typed and checked | Pipeline variables only on GitLab before 17.11 | 17.11 |
| A database for tests | `services:` with an `alias`; on Kubernetes also `HEALTHCHECK_TCP_PORT` | Testcontainers only on runners that give a Docker API, see `references/executors.md` | |
| A container image | Jib, no daemon, see the containers skill | A Dockerfile build only with a runner that allows it | |
| A deploy by hand | `when: manual` on the job, outside `rules` | `rules: - when: manual` with `allow_failure: true` when it depends on a condition | |
| One deploy at a time | `resource_group: production` | | |
| Retry on infrastructure errors | `retry: {max: 2, when: [runner_system_failure, stuck_or_timeout_failure, scheduler_failure]}` | Never retry `script_failure`: it hides flaky tests | |
| Stop outdated pipelines | `interruptible: true` in `default` | | |

## 3. Write it

Start from `references/patterns.md`: the `workflow`, then a Maven or Gradle job, then what the project needs from
step 2. Keep `default:` for `image`, `interruptible` and `cache`; put `before_script` there only if every job needs it.

| Case | How |
|---|---|
| Version-dependent keywords | Check step 1 against the Since column, and the `{{< history >}}` notes of the keyword in the GitLab docs |
| A job for `main` only | `rules: - if: $CI_COMMIT_BRANCH == $CI_DEFAULT_BRANCH`; in a merge request pipeline `CI_COMMIT_BRANCH` is empty |
| A tag release | `rules: - if: $CI_COMMIT_TAG` |
| A job that may fail | `allow_failure: true` makes the pipeline pass with a warning: only for jobs nobody waits for |
| Cleanup after the job | `after_script` runs in a new shell: it sees no exported variables, and its failure does not fail the job |
| Test reports | `artifacts:reports:junit`, uploaded also when the job fails; `artifacts:paths` need `when: always` for that |

## 4. Review

| Look for | Why |
|---|---|
| `rules` with `merge_request_event` and no `workflow:rules` | A push to a branch with an open merge request runs two pipelines |
| `rules: - changes:` without `compare_to` | True for every file on the first push of a new branch |
| `rules: - when: manual` without `allow_failure: true` | The pipeline stops there as `manual`; later stages wait |
| `needs:` on a job that `rules` can leave out | The pipeline is not created; `optional: true` |
| `only` or `except` | Cannot be mixed with `rules`; replace them |
| An anchor `*name` defined in another file | `An alias referenced an unknown anchor`: use `extends` or `!reference` |
| `extends` and a list such as `script` or `rules` in the job | The job's list replaces the inherited one; only hashes such as `variables` merge |
| A cache path such as `~/.m2` | Outside the project: not cached, a warning only |
| A cache on Kubernetes without a distributed cache | Written to the pod and lost: every job starts empty |
| `KUBERNETES_MEMORY_LIMIT` in a job | Ignored without an error unless the runner allows it; the JVM sizes its heap from the real limit |
| A service without `alias`, or two on one port, on Kubernetes | No host name from the image; both names reach the service that took the port |
| A protected variable used on all branches | Empty on unprotected branches and in their merge request pipelines |
| `image:` or `services:` for a shell runner | Ignored without a warning: the job runs on the runner's machine |
| `include: project` without `ref` | Every change in the template project reaches every pipeline at once |

## Verify

1. `glab ci lint --dry-run --ref <branch>` passes, and the jobs it lists are the jobs you expect, see gitlab-ci-test.
2. A push to a scratch branch with an open draft merge request creates one pipeline.
3. A job log shows `Successfully extracted cache` on the second run, or you know why there is no cache.

## Sources

- [CI/CD YAML syntax reference](https://docs.gitlab.com/ci/yaml/)
- [Merge request pipelines](https://docs.gitlab.com/ci/pipelines/merge_request_pipelines/)
- [Caching in GitLab CI/CD](https://docs.gitlab.com/ci/caching/)
- [CI/CD inputs](https://docs.gitlab.com/ci/inputs/)
- [CI/CD components](https://docs.gitlab.com/ci/components/)
- [Kubernetes executor](https://docs.gitlab.com/runner/executors/kubernetes/)
