# Kubernetes and shell runners

The same `.gitlab-ci.yml` behaves differently on each executor, without an error. Each statement below was tested with
GitLab Runner 18.11 on k3s (Kubernetes executor) and in the runner's own container (shell executor), unless it names a
source.

## Kubernetes executor

Each job is a pod: a `build` container with the job's `image`, a `helper` container that clones and handles caches and
artifacts, and one container for each service. They share one network namespace.

| Topic | What happens | What to do |
|---|---|---|
| Service host names | The `alias` and `localhost` reach the service; the image name, such as `postgres` or `library-postgres`, does not resolve | An `alias` on every service |
| Service start | The script starts at once, before the service listens: the first connection is refused | `HEALTHCHECK_TCP_PORT` in the service's `variables`: the runner waits for that port |
| Two services on one port | The second cannot bind the port; both aliases reach the first, the job does not fail | One service per port; change the port of the second in its `command` |
| Cache | Without a distributed cache the runner keeps the cache in the pod, which is deleted after the job: the next job, also in the same pipeline, starts empty | Ask the runner administrators for `[runners.cache]` with S3, GCS or Azure; meanwhile, pass files between jobs with artifacts |
| Memory | The build container gets the runner's `memory_limit`; `KUBERNETES_MEMORY_LIMIT` in a job is ignored without a warning unless the runner sets `memory_limit_overwrite_max_allowed` | Read the limit in the job: `cat /sys/fs/cgroup/memory.max` |
| JVM heap | The JVM takes 25 % of the container limit, with Serial GC below 2 CPUs or 1792 MB: 256 MB in a 1 GiB pod | `JAVA_TOOL_OPTIONS: "-XX:MaxRAMPercentage=75"`, see the containers skill |
| Shell | The runner uses bash if the image has it, else `sh`; it turns on `errexit` and `pipefail` where the shell supports them | Images with bash, such as `eclipse-temurin` |
| Docker | No Docker daemon: Testcontainers, `docker build` and Docker-in-Docker fail, unless the runner runs privileged pods | Services for databases; Jib for images |

The cache on Kubernetes, from the [Kubernetes executor documentation](https://docs.gitlab.com/runner/executors/kubernetes/#using-the-cache-with-the-kubernetes-executor):
the runner mounts `/cache` in the pod, and keeps a cache between jobs only in the storage that `[runners.cache]` or a
persistent volume gives it.

## Shell executor

The job runs as the `gitlab-runner` user on the runner's machine, in
`<working-directory>/builds/<short-token>/<concurrent-id>/<namespace>/<project>`.

| Topic | What happens | What to do |
|---|---|---|
| `image:` and `services:` | Ignored, without a line in the job log | Install Java and the databases on the machine, or use tags to send these jobs to a Kubernetes runner |
| Shell | bash, with `errexit` and `pipefail`: `false \| tee out.txt` fails the job | |
| Cache | Kept on the machine in `<working-directory>/cache/<namespace>/<project>`: a job on another runner does not see it | One runner per project, or a distributed cache |
| State | Files outside the build directory stay for the next job, such as `~/.m2` | Keep everything under `$CI_PROJECT_DIR` |
| Java and tools | The versions installed on the machine | `./mvnw` and `./gradlew`, and a toolchain for the JDK |

## Choose the runner of a job

`tags:` choose the runner. A job without tags runs on any runner that takes untagged jobs; check
**Settings > CI/CD > Runners** for which ones do.

```yaml
# gitlab-ci: tags
verify:
  tags: [kubernetes]
  script:
    - ./mvnw --batch-mode verify
```
