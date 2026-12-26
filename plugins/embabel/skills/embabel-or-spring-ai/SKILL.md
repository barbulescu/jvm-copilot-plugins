---
name: embabel-or-spring-ai
description: Choose between Embabel Agent and Spring AI for an LLM feature in a Spring Boot application, or use both - what each one does, which one fits which job, how mature each one is, and how each one fits Kotlin, compared on Embabel 1.5.6 and Spring AI 2.1.1. Use when someone asks whether to use Embabel or Spring AI, wants agents in a Spring AI application, or plans an AI feature on the JVM. For the code, use embabel-code, or the spring-ai plugin.
---

# Embabel or Spring AI

**Embabel runs on Spring AI.** Spring AI is the layer that talks to the models: `ChatClient`, tools, structured
output, memory, RAG and MCP. Embabel 1.5.6 depends on Spring AI 2.0.3 and adds an agent model on top: typed actions
that a planner chains toward a goal. So the question is whether the feature needs a planner, not which library calls
the model.

## Features

| | Spring AI 2.1 | Embabel 1.5 |
|---|---|---|
| Programming model | `ChatClient` calls in your code, with advisors around them | `@Agent` classes whose `@Action` functions a planner chains by their types toward an `@AchievesGoal` |
| Control flow | Your code; the model only picks tools | The GOAP planner by default, also Utility AI and a supervisor; it plans again after each action; `@State` for branches and loops |
| Models | A starter and a `ChatModel` bean per provider | A starter per provider with a catalog of models, a model per call with `withLlm(...)`, cost and usage tracking |
| Structured output | `entity<T>()` | `createObject<T>()`, with Bean Validation and another call when the answer is invalid |
| Tools | `@Tool`, `FunctionToolCallback`, tools of MCP servers | `@LlmTool`, objects with Spring AI `@Tool` functions, tool groups, tools of MCP servers |
| MCP server | `@McpTool` functions | Goals with `Export(remote = true)`, through the MCP server of Spring AI |
| Conversation state | Session memory with advisors | A blackboard per agent process |
| Human in the loop | Your code | Confirmations and forms, which an MCP client answers with the `_confirm` and `submitFormAndResumeProcess` tools |
| Other agents | MCP | MCP, and A2A, incubating |
| Tests without a model | A scripted `ChatModel` of your own | `FakeOperationContext` and `EmbabelMockitoIntegrationTest` in `embabel-agent-test` |

## Which one for which job

| Job | Use |
|---|---|
| A summary, a classification, an extraction into a data class | Spring AI: one `ChatClient` call, where a planner adds nothing |
| A chat that answers with your services as tools | Spring AI, with tools and session memory |
| MCP tools for other agents, from existing services | Spring AI `@McpTool`; Embabel when one tool is a goal of several steps |
| A workflow of several model calls and services with typed intermediate results, where the next step depends on what is known | Embabel |
| Draft, review and revise loops, or a person who confirms in the middle | Embabel, `@State` classes and forms |
| An application that follows the newest Spring Boot | Spring AI: Embabel 1.5.6 is built and tested on Spring Boot 4.1 and Spring AI 2.0, while Spring AI 2.1 needs Spring Boot 4.2. Embabel 1.5.6 passed the tool and structured output probes of embabel-code on Spring Boot 4.2.1 with Spring AI 2.1.1, which its project does not test |

**Both in one application** works: Embabel for the agents, Spring AI for the single calls. Embabel creates its models
without Spring AI beans, so the Spring AI part needs its own model starter and `spring.ai.*` properties, see the
pitfalls of embabel-code.

## Maturity

| | Spring AI | Embabel |
|---|---|---|
| First release | 1.0.0 on 19 May 2025 | 1.0.0 on 20 July 2026 |
| Lines | 1.1.0 on 12 November 2025, 2.0.0 on 12 June 2026, 2.1.0 on 19 November 2026; 2.1.1 and 2.0.4 on 17 December 2026 | 1.0 on Spring Boot 3.5; 1.5.0 on 11 August 2026, on Spring Boot 4; 1.5.6 on 23 December 2026 |
| Owner | Broadcom, the Spring team | Embabel Pty Ltd, led by Rod Johnson, who created Spring |
| License | Apache 2.0 | Apache 2.0 |
| GitHub on 26 December 2026 | 9,796 stars, 410 contributors, since June 2023 | 4,594 stars, 81 contributors, since April 2025 |
| Stability | Major versions break APIs: 2.0 moved to Spring Boot 4 and Jackson 3 | Each module is Stable, Incubating or Experimental: `embabel-agent-api` and the main starters are Stable, A2A and BYOK Incubating; APIs with `@ApiStatus.Experimental` may change; a patch release can remove models from the catalog |
| Lag | - | Follows Spring AI: 1.5.6 is on Spring AI 2.0.3, though 2.0.4 and 2.1.1 came out a week before it |

Embabel is the younger and smaller project, with one company behind it, and it moves fast: six patch releases of 1.5
in four months. Spring AI is older and larger, and the Spring team patches two lines at once.

## Kotlin

| | Spring AI 2.1 | Embabel 1.5 |
|---|---|---|
| Written in | Java, with Kotlin extensions | Kotlin |
| Typed answers | `entity<T>()` | `createObject<T>()` |
| Default value on a tool parameter | Never applied: the parameter is required, and a missing argument fails | Applied, and the parameter is optional |
| `internal` tool function | Renamed to `lookup$shop` | Keeps its name |
| `suspend` tool function | Fails on every call | Fails on every call |
| Value class tool parameter | Renames the tool | Fails on every call |
| Coroutines | None: `stream().content().asFlow()` | None: `invokeAsync(...).await()`; a `suspend` action leaves the plan stuck |

Both are tested in this repository: see the pitfalls of embabel-code and of spring-ai-code.

## Recommendation

1. Start with Spring AI for single calls, chats with tools, RAG and MCP tools. Most features stop there.
2. Use Embabel when the feature is a workflow: several typed steps, an order that depends on what is known, loops,
   people who confirm, a model per step. Write a planning test for each goal from day one.
3. With Embabel, pin the version, read the release notes of each patch for models removed from the catalog, and expect
   to wait for the Spring Boot and Spring AI versions that Embabel supports.

## Sources

- [Embabel Agent guide 1.5.6](https://docs.embabel.com/embabel-agent/guide/1.5.6/)
- [Embabel modules and their status](https://docs.embabel.com/embabel-agent/guide/1.5.6/#overview__modules)
- [Embabel and Spring](https://docs.embabel.com/embabel-agent/guide/1.5.6/#reference.spring)
- [Choosing a planner](https://docs.embabel.com/embabel-agent/guide/1.5.6/#reference.planners)
- [embabel-agent releases](https://github.com/embabel/embabel-agent/releases)
- [Spring AI 2.1 reference](https://docs.spring.io/spring-ai/reference/2.1/index.html)
- [spring-ai on GitHub](https://github.com/spring-projects/spring-ai)
