---
name: clean-design-refactor
description: Improve a rotten design in a legacy Java or Kotlin application without changing what it does - pin the behavior, guard the structure with tests and PMD, then one small move per commit, such as breaking a package cycle, replacing a static call, giving a copied rule one home, publishing a contract between features, or growing a Spring Modulith monolith. Use when asked to modernize, untangle or restructure an application, break cycles, split a large class, or stop knowledge leaking between features. To find what to improve first, use clean-design-assess.
---

# Improve a rotten design step by step

**Never redesign a legacy application in one go.** Pin what it does, then make one small move at a time, each a commit
with all tests green, each measured. `references/moves.md` applies the moves to a sample shop: its two package cycles
go away, `NCCD` falls from 1.63 to 0.88, and the same tests pass before and after each move. `references/knowledge.md`
does the same for knowledge that leaks without an import: a copied rule, a status number, another feature's model.

## Rules

- **Safety net first:** tests at an entry point that the moves do not change, such as an HTTP API, a facade or the
  public methods of a service. See the `spring-test-legacy` skill for Spring Boot applications, and the `pitest-run`
  skill to check that the tests notice changes.
- **One move per commit,** with all tests green. A move that needs a second move to compile is too big.
- **Guard the structure:** a rule for cycles or layers that fails on new violations, frozen at today's state if needed,
  see the `archunit-code` skill. The number of frozen violations only goes down.
- **Keep production behavior,** including log lines and error messages that someone may depend on. Say when a move
  changes one.
- **Measure before and after** with the test of the `clean-design-assess` skill.
- Follow the design rules of the `java-code`, `kotlin-code` and `spring-boot-code` skills for the new code.

## 1. Pin the behavior

Write characterization tests through the entry point: call it with typical and edge inputs and assert what it does
today, even when it looks wrong. In the sample, `ShopTest` places orders through the `Shop` facade and checks the price,
the invoice and the mail. It runs unchanged before and after every move.

## 2. Guard the structure

Keep the metrics test of the `clean-design-assess` skill: its cycle rule fails on a new cycle, and `MAX_NCCD` on a new
dependency between packages. With old cycles, freeze the rule so that only new ones fail; lower `MAX_NCCD` after each
move. With Spring Boot, `ApplicationModules.of(Application.class).verify()` of Spring Modulith checks cycles between the
top-level packages and access to their internals, see step 4.

Then guard each move: with the compiler where it can (`private`, package-private, an enum, a separate module), with a
rule where it cannot. `references/knowledge.md` names the guard of each move against leaking knowledge. In Java, PMD's
GodClass and CPD in the build fail on a new god class and on new copied code, with today's findings frozen: see
`references/pmd-guard.md` for Maven and Gradle.

## 3. Choose the move

| Problem | Move | Sample |
|---|---|---|
| Package A calls B to ask for data, and B calls A | **Invert the dependency:** an interface in A that says what A needs, implemented in B | `OrderHistory` in `moves.md` |
| Package A calls B to tell it something happened, and B uses A's types | **Let B listen:** a listener interface in A, implemented in B, registered by the wiring | `OrderListener` in `moves.md` |
| A static call to I/O or to global state | **Inject a collaborator:** a functional interface, the static method passed as a method reference | `Notifier` in `moves.md` |
| Business rules mixed with I/O | **Pull out a pure function:** the rule takes values and returns a value, the service does the I/O | `Pricing` in `moves.md` |
| A god class with many reasons to change | **Split by use case:** one class per use case, the old class keeps its methods and delegates, the callers move one by one, then the old class goes | - |
| Bean cycles hidden by `@Lazy`, setter injection or `spring.main.allow-circular-references` | Break the cycle with one of the moves above, **then** constructor injection | - |
| Packages by layer: `controller`, `service`, `repository` | **Package by feature:** move the classes of one feature into one package, make what others need public and the rest package-private | - |
| The same rule in two features, often a pair of files that change together | **One home for the rule:** a method on the type whose data it uses; every other place calls it | `Order.gold()` in `knowledge.md` |
| A number or string whose meaning several places know, such as status `3` | **A type instead of the value:** an enum or a value class | `OrderStatus` in `knowledge.md` |
| A feature that reads another feature's model field by field | **Publish a contract:** a type in the owner's `api` package with only what the reader needs | `CancelledOrder` in `knowledge.md` |
| A part of `util` or `common` with one user | **Move it to its user** | `StoreUtils` in `knowledge.md` |
| Two classes in different packages that always change together and serve one concept | **Move them together** into one package | - |
| A subsystem to replace | **Strangler:** put an interface in front, route one use case at a time to the new code, remove the old code at the end | - |

Each move keeps the old public methods until their last caller has moved. Remove them in their own commit.

## 4. Grow modules

A Spring Boot application becomes a modular monolith when its top-level packages under the main class are modules: the
base package of a module is its API, its subpackages are internal. Add `spring-modulith-starter-test` and the test from
`references/moves.md`. It fails with each `Cycle detected` and each `depends on non-exposed type`, with the module and
type named; fix them with the moves of step 3, one per commit.

| Spring Boot | Spring Modulith |
|---|---|
| 3.5 | 1.4 |
| 4.2 | 2.2 |

## 5. Kotlin

The moves are the same. A `fun interface` takes a lambda as the collaborator, a top-level function or an `object` holds
a pure rule. **`internal` is visible in the whole compilation module, not only the package:** within one Maven or Gradle
module, keep the boundaries with the rule of step 2, not with `internal`.

## 6. Verify

1. All tests pass after each move, and the characterization tests did not change.
2. The cycle rule or `verify()` passes, or has fewer frozen violations than before.
3. Report each move with its commit, the metrics before and after, and the next moves.

## Reviews

Report in this order, each with the file, the line and the consequence:

1. A move without a test that covers the changed behavior
2. A characterization test changed in the same commit as a move
3. A new cycle, a frozen violation added, or a PMD or CPD freeze widened
4. A move that changes production behavior without saying so
5. Old methods removed while callers remain
6. A copy of a rule or of a status value that a move left behind

## Sources

- [Spring Modulith reference: verifying application module structure](https://docs.spring.io/spring-modulith/reference/verification.html)
- [Kotlin visibility modifiers](https://kotlinlang.org/docs/visibility-modifiers.html)
- [Martin Fowler: Strangler Fig Application](https://martinfowler.com/bliki/StranglerFigApplication.html)
