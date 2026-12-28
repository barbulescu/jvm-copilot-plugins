# Pitfalls of GitLab CI/CD pipelines

Each row was tested on GitLab CE 17.11.7 and 18.11.15 (GitLab 17.11, GitLab 18.11) with GitLab Runner 17.11.4 and
18.11.4, with the shell executor (Shell) and the Kubernetes executor on k3s (Kubernetes). A probe pushes the
configuration and reads the pipelines, jobs and logs through the API.

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| `rules` with `if: $CI_PIPELINE_SOURCE == "merge_request_event"` and `if: $CI_COMMIT_BRANCH`, and no `workflow:rules` | A push to a branch with an open merge request runs two pipelines: one for the branch, one for the merge request | No merge request rule at all, or the `workflow` of `patterns.md` | GitLab 17.11, GitLab 18.11 |
| `rules: - changes:` without `compare_to` | The first push of a new branch runs the job, whatever files changed; the next pushes compare with the previous push | `compare_to: refs/heads/main` | GitLab 17.11, GitLab 18.11 |
| `rules: - when: manual` without `allow_failure` | The pipeline stops with the status `manual`; the jobs of later stages stay `created` until someone runs it. `when: manual` outside `rules` lets them run | `allow_failure: true` in the rule, unless the stop is wanted | GitLab 17.11, GitLab 18.11 |
| `needs:` on a job that `rules` leave out | No pipeline is created: `'b' job needs 'a' job, but 'a' does not exist in the pipeline`. `glab ci lint` without `--dry-run` says the file is valid | `needs: [{job: a, optional: true}]`, or the same `rules` on both | GitLab 17.11, GitLab 18.11 |
| `only` or `except` with `rules` in one job | `config key may not be used with rules`: the file is invalid | `rules` only | GitLab 17.11, GitLab 18.11 |
| A YAML anchor `*name` defined in an included file | `An alias referenced an unknown anchor`: anchors work only inside one file | `extends`, or `!reference [.name, script]` | GitLab 17.11, GitLab 18.11 |
| `extends` and a job that sets `script` or `rules` | The job's list replaces the inherited list; only hashes such as `variables` merge | Repeat the inherited lines, or `!reference` them | GitLab 17.11, GitLab 18.11 |
| Unquoted `variables` such as `VERSION: 1.10` or `FLAG: yes` | The job gets `1.1` and `true` | Quote every value: `VERSION: "1.10"` | Shell 17.11, Shell 18.11 |
| A protected variable used on every branch | Empty on unprotected branches and in their merge request pipelines, without an error | Use it only in jobs for protected branches and tags, and fail early when it is empty | Shell 17.11, Shell 18.11 |
| `if: $CI_COMMIT_BRANCH` in a merge request pipeline | `CI_COMMIT_BRANCH` is empty there: the rule is false | `CI_COMMIT_REF_NAME`, or `CI_MERGE_REQUEST_SOURCE_BRANCH_NAME` | Shell 17.11, Shell 18.11 |
| A `$` in the value of a variable created through the API without `raw: true` | Expanded as a variable reference: `plain$HOME` arrives as `plain` | `raw: true`, or **Expand variable reference** off in the UI | Shell 17.11, Shell 18.11 |
| A cache or artifact path outside the project, such as `$HOME/.m2/repository` | Not cached: `processPath: artifact path is not a subpath of project directory`, a warning only, and the job passes | `-Dmaven.repo.local=$CI_PROJECT_DIR/.m2/repository`, `GRADLE_USER_HOME: $CI_PROJECT_DIR/.gradle` | Shell 17.11, Shell 18.11 |
| A developer's pipeline on an unprotected branch with the cache of `main` | The key gets `-non_protected`, `main` writes `-protected`: the branch never reads the cache of `main`, even with the same `key:files` | Accept the first miss, or turn off **Use separate caches for protected branches** if unprotected branches may write what protected ones read | Shell 17.11, Shell 18.11 |
| `artifacts:paths` of a job that fails | Not uploaded: the default is `when: on_success`. `artifacts:reports:junit` is uploaded anyway | `when: always` for logs and reports you need after a failure | Shell 17.11, Shell 18.11 |
| `after_script` that uses an exported variable or fails | It runs in a new shell and does not see `export`ed values; when it fails the job passes with `WARNING: after_script failed, but job will continue unaffected` | Cleanup only; checks belong in `script` | Shell 17.11, Shell 18.11 |
| `image:` and `services:` for a shell runner | Ignored without a line in the log: the job runs with the machine's tools | Tags that send the job to a Kubernetes runner | Shell 17.11, Shell 18.11 |
| A cache on Kubernetes without a distributed cache | `Cache will be stored only locally`: in the pod, which is deleted; the next job, also in the same pipeline, starts with `Cache file does not exist` | A distributed cache in `[runners.cache]`; artifacts to pass files in one pipeline | Kubernetes 17.11, Kubernetes 18.11 |
| `KUBERNETES_MEMORY_LIMIT` in a job, on a runner without `memory_limit_overwrite_max_allowed` | Ignored without a warning: the container keeps the runner's `memory_limit`, and the JVM takes 256 MB of 1 GiB with Serial GC | Ask for an overwrite maximum; `JAVA_TOOL_OPTIONS: "-XX:MaxRAMPercentage=75"` | Kubernetes 17.11, Kubernetes 18.11 |
| A service without `alias` on Kubernetes | The image name does not resolve: `bad address 'nginx'`; only `localhost` reaches it | `alias:` on every service | Kubernetes 17.11, Kubernetes 18.11 |
| A service that starts slowly on Kubernetes | The script starts at once: `Connection refused` | `HEALTHCHECK_TCP_PORT` in the service's `variables` | Kubernetes 17.11, Kubernetes 18.11 |
| Two services on one port on Kubernetes | Both aliases reach the service that bound the port first; the job passes and talks to the wrong service | One service per port | Kubernetes 17.11, Kubernetes 18.11 |
| `include: project` without `ref` | The default branch of the template project: every change there reaches every pipeline at the next run | `ref:` a tag | GitLab 17.11, GitLab 18.11 |
| An input name that the included file does not declare | `unknown input arguments`: no pipeline | The names of its `spec:inputs` | GitLab 17.11, GitLab 18.11 |
| `component: ...@~latest` of a project that is not in the catalog | `The ~latest version reference is not supported for non-catalog resources` | A tag, or publish the project in the catalog | GitLab 17.11, GitLab 18.11 |
