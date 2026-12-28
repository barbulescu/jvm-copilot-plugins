# Pipeline patterns

Each block passes `glab ci lint --dry-run` on GitLab 17.11 and 18.11. The first line names the block for the check in
`tests/gitlab-ci`; keep it when you copy a block, or drop it, it is a comment.

## Branch pipelines or merge request pipelines

Without any `rules` that name `merge_request_event`, GitLab runs branch pipelines only, and the merge request shows the
status of the branch's last pipeline. That is the simplest choice, and it needs no `workflow`.

When a job needs merge request pipelines, put this at the top. A push to a branch with an open merge request then runs
the merge request pipeline only, and a branch without one runs a branch pipeline:

```yaml
# gitlab-ci: workflow
workflow:
  rules:
    - if: $CI_PIPELINE_SOURCE == "merge_request_event"
    - if: $CI_COMMIT_BRANCH && $CI_OPEN_MERGE_REQUESTS
      when: never
    - if: $CI_COMMIT_BRANCH
    - if: $CI_COMMIT_TAG
```

In a merge request pipeline `CI_COMMIT_BRANCH` is empty; use `CI_COMMIT_REF_NAME` for the branch name in scripts, and
`CI_MERGE_REQUEST_TARGET_BRANCH_NAME` for the target.

## Maven

```yaml
# gitlab-ci: maven
variables:
  MAVEN_OPTS: "-Dmaven.repo.local=$CI_PROJECT_DIR/.m2/repository"
  MAVEN_CLI_OPTS: "--batch-mode --no-transfer-progress --errors --show-version"
  # Each JVM of the job, Maven and the test forks, takes 75 % of the container's memory limit, not 25 %.
  JAVA_TOOL_OPTIONS: "-XX:MaxRAMPercentage=75"

default:
  image: eclipse-temurin:25-jdk
  interruptible: true
  cache:
    key:
      files: [pom.xml]
    paths: [.m2/repository]

verify:
  stage: test
  script:
    - ./mvnw $MAVEN_CLI_OPTS verify
  artifacts:
    reports:
      junit:
        - "**/target/surefire-reports/TEST-*.xml"
        - "**/target/failsafe-reports/TEST-*.xml"
```

- `key: files: [pom.xml]`: a new cache when the root `pom.xml` changes. The key takes at most two files, so keep the
  versions of a multi-module build in the root `pom.xml`.
- The JUnit reports are uploaded also when the job fails; `when: always` is needed only for `artifacts:paths`.
- `JAVA_TOOL_OPTIONS` reaches every JVM, and each prints `Picked up JAVA_TOOL_OPTIONS` on stderr. Use `MAVEN_OPTS` and
  the Surefire `argLine` instead if a script parses that output.
- On Kubernetes, the cache needs a distributed cache, see `executors.md`.

## Gradle

```yaml
# gitlab-ci: gradle
variables:
  GRADLE_USER_HOME: "$CI_PROJECT_DIR/.gradle"
  GRADLE_OPTS: "-Dorg.gradle.daemon=false"
  JAVA_TOOL_OPTIONS: "-XX:MaxRAMPercentage=75"

default:
  image: eclipse-temurin:25-jdk
  interruptible: true
  cache:
    key:
      files: [gradle/wrapper/gradle-wrapper.properties, gradle/libs.versions.toml]
    paths: [.gradle/caches, .gradle/wrapper]

build:
  stage: test
  script:
    - ./gradlew build --console=plain
  artifacts:
    reports:
      junit: "**/build/test-results/test/TEST-*.xml"
```

## A database for the tests

Testcontainers needs a Docker API, which Kubernetes and shell runners do not give. A service gives the database
instead; the spring-boot-devcontainer-ci skill turns a Spring Boot project with `jdbc:tc:` URLs into this.

```yaml
# gitlab-ci: postgres
integration-test:
  stage: test
  image: eclipse-temurin:25-jdk
  services:
    - name: postgres:17
      alias: postgres
      variables:
        # Kubernetes: the runner waits for this port before the script starts.
        HEALTHCHECK_TCP_PORT: "5432"
  variables:
    POSTGRES_DB: app
    POSTGRES_USER: app
    POSTGRES_PASSWORD: app
    SPRING_DATASOURCE_URL: "jdbc:postgresql://postgres:5432/app"
    SPRING_DATASOURCE_USERNAME: app
    SPRING_DATASOURCE_PASSWORD: app
  script:
    - ./mvnw --batch-mode verify
```

The `POSTGRES_*` variables of the job reach the service too. On a shell runner `services:` does nothing: the database
must run on that machine.

## Manual deploy, one at a time

```yaml
# gitlab-ci: deploy
deploy:
  stage: deploy
  script:
    - ./deploy.sh production
  environment:
    name: production
  resource_group: production
  rules:
    - if: $CI_COMMIT_BRANCH == $CI_DEFAULT_BRANCH
      when: manual
      allow_failure: true
```

Without `allow_failure: true`, a manual job in `rules` blocks the pipeline: its status stays `manual` and later stages
never start. `when: manual` outside `rules` is `allow_failure: true` already.

## Jobs for changed files

```yaml
# gitlab-ci: changes
backend:
  stage: test
  script:
    - ./mvnw --batch-mode -pl backend -am verify
  rules:
    - changes:
        paths: [backend/**/*, pom.xml]
        compare_to: refs/heads/main
```

Without `compare_to`, `changes` is true for any file on the first push of a new branch, and compares with the previous
push after that.

## A template shared by projects

The template project holds a file with an input header; the inputs are checked when a pipeline includes it:

```yaml
# gitlab-ci: template
spec:
  inputs:
    stage:
      default: test
    java:
      default: "25"
      options: ["17", "21", "25"]
---
maven-verify:
  stage: $[[ inputs.stage ]]
  image: eclipse-temurin:$[[ inputs.java ]]-jdk
  script:
    - ./mvnw --batch-mode verify
```

A project includes it at a tag, so that a change in the template reaches it only when the project moves the tag:

```yaml
# gitlab-ci: include-project
include:
  - project: platform/ci-templates
    ref: 1.4.0
    file: templates/maven.yml
    inputs:
      java: "21"
```

An unknown input or a value outside `options` stops the pipeline before it starts. A CI/CD component is the same
file under `templates/` of a component project, included with
`component: $CI_SERVER_FQDN/platform/ci-templates/maven@1.4.0`. Components add the catalog and `~latest`, which
works only for projects published in the catalog.

## Inputs for a pipeline started by hand

```yaml
# gitlab-ci: pipeline-inputs
spec:
  inputs:
    environment:
      options: [staging, production]
      default: staging
    skip-tests:
      type: boolean
      default: false
---
deploy:
  script:
    - ./deploy.sh $[[ inputs.environment ]] $[[ inputs.skip-tests ]]
```

Start it with `glab ci run -b main --input environment:production --input 'skip-tests:bool(true)'`. A value outside
`options` is refused with `cannot be used because it is not in the list of allowed options`. Since GitLab 17.11.
