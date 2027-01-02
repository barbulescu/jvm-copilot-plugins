---
name: gitlab-ci-test
description: Test GitLab CI/CD pipelines before and after the push on self-managed GitLab 17.x and 18.x - glab ci lint with a dry run for a branch, the jobs a push would create, the merged configuration with includes and extends, and a scratch branch with a draft merge request whose pipelines are read with glab and cleaned up. Use when a .gitlab-ci.yml, an included template or a component changes, or when a pipeline does not run the jobs you expect. For writing pipelines and their traps, use gitlab-ci-code.
---

# Test GitLab CI/CD pipelines

**A valid file is not a correct pipeline.** `glab ci lint` without `--dry-run` accepts a `needs` on a job that the
rules leave out, and no lint shows what a merge request pipeline will do. Test in three steps, each one costlier than the
one before: lint with a dry run, read the jobs it would create, then a scratch branch with a draft merge request.

## Rules

- **Push what the lint should see:** `glab ci lint` and `glab ci config compile` send the local `.gitlab-ci.yml`, but
  read every `include` from the server. A local change to an included file is invisible until it is pushed.
- **A dry run simulates a push pipeline on one ref:** branch rules are evaluated, merge request rules are not. For
  those, the scratch merge request of step 4.
- **Scratch branches start with `ci/`** and are deleted after the test, with their merge request.
- **No variables that only the test needs in `.gitlab-ci.yml`:** pass them as inputs, see gitlab-ci-code.

## 1. Set up glab

| Need | How |
|---|---|
| Install | `glab` 1.141 or later, see [the GitLab CLI](https://docs.gitlab.com/cli/) |
| Sign in to a self-managed GitLab | `glab auth login --hostname gitlab.example.com`, with a token with the `api` scope |
| GitLab over HTTP | `glab config set --host gitlab.example.com api_protocol http` |
| Which project | The `origin` remote of the clone, or `-R group/project` |
| GitLab version | `glab api version` |

## 2. Lint with a dry run

```bash
glab ci lint                                  # syntax, keywords and includes
glab ci lint --dry-run --ref "$(git branch --show-current)"
```

The dry run creates the pipeline in memory for that ref and fails on what only pipeline creation finds: `needs` on a
job that is not there, inputs that are not declared, a component that does not resolve. It exits with 1 when the file
is invalid, so a script can stop on it. Lint the branch that will run the change, and `main` when the change touches
rules for the default branch.

## 3. Read the jobs and the merged configuration

The jobs that a push to `main` creates, with their stages:

```bash
glab api -X POST "projects/:id/ci/lint" -F "content=@.gitlab-ci.yml" -F dry_run=true -F ref=main -F include_jobs=true --jq '.jobs[] | .name + " " + .stage'
```

`glab ci lint --include-jobs` does not print the jobs; the API call above does. Compare them with what the change
should do: a new rule that leaves out a job, or a job that now runs on every branch.

The configuration after `include`, `extends` and `!reference`, as GitLab sees it:

```bash
glab ci config compile
glab ci config compile --job verify           # the script of one job
```

Read the job you changed: a `script` or `rules` list in a job replaces the one it `extends`.

## 4. Run it on a scratch branch

```bash
git switch -c ci/try-cache
git commit -am "Try the Maven cache"
git push -o ci.skip origin ci/try-cache       # the branch, with a skipped pipeline
glab mr create --draft --fill --push=false --target-branch main --yes   # starts the merge request pipeline
glab ci status --wait --compact               # exits with 1 when the pipeline fails
glab ci list --source merge_request_event
glab ci trace verify                          # the log of one job
```

Open the merge request before the first pipeline. With `git push -o merge_request.create`, GitLab sometimes starts
the branch pipeline before the merge request exists: `$CI_OPEN_MERGE_REQUESTS` is empty, and the first push runs a
`push` and a `merge_request_event` pipeline. Once the merge request is open, each push runs one pipeline.

| Check | How |
|---|---|
| One pipeline per push | `glab ci list`: one entry for the last commit, not one `push` and one `merge_request_event`; the `skipped` one of the first push aside |
| The right jobs | `glab ci status --compact` lists them |
| The cache | `glab ci trace verify`: `Successfully extracted cache` on the second push; `No URL provided, cache will not be uploaded` means no distributed cache |
| A manual job | `glab ci status --wait --fail-on-manual blocking` exits with 1 when a blocking manual job did not run |
| A run with inputs | `glab ci run -b ci/try-cache --input environment:staging` |
| A protected branch rule | Not on a scratch branch: protected variables are empty there. Review it, and watch the first run on `main` |
| Push without a pipeline | `git push -o ci.skip`: GitLab records a `skipped` pipeline |

## 5. Test a shared template or component

A change to a template reaches every project that includes it without a `ref`. Test it before the tag:

1. Push the change to a `ci/` branch of the template project.
2. In a consumer project, on a scratch branch, set `ref:` of the `include`, or `@` of the `component`, to that branch.
3. Steps 2 to 4 in the consumer; then tag the template, and move the consumers to the tag.

A component project tests itself in its own `.gitlab-ci.yml` with
`component: $CI_SERVER_FQDN/$CI_PROJECT_PATH/<name>@$CI_COMMIT_SHA`.

## 6. Clean up

```bash
glab mr close ci/try-cache
git push origin --delete ci/try-cache
glab ci delete <pipeline-id>                  # optional: the pipelines of the scratch branch
```

## Verify

1. `glab ci lint --dry-run --ref <branch>` passes for each branch the change affects.
2. The scratch merge request ran one pipeline per push, with the jobs you listed in step 3.
3. The scratch branch and its merge request are gone.

## Sources

- [GitLab CLI: glab ci lint](https://docs.gitlab.com/cli/ci/lint/)
- [CI Lint API](https://docs.gitlab.com/api/lint/)
- [Push options](https://docs.gitlab.com/topics/git/commit/#push-options)
- [Merge request pipelines](https://docs.gitlab.com/ci/pipelines/merge_request_pipelines/)
