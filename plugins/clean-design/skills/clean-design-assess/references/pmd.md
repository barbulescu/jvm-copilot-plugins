# PMD

## The command line

Download `pmd-dist-7.30.0-bin.zip` from the
[GitHub release of PMD 7.30.0](https://github.com/pmd/pmd/releases/tag/pmd_releases%2F7.30.0), unzip it and run
`pmd-bin-7.30.0/bin/pmd`, or `pmd.bat` on Windows. It holds PMD and CPD for all languages and needs no change to the
build. To keep the findings from coming back, the `clean-design-refactor` skill adds both to the build.

## On a sample

The check runs the commands of step 6 on a generated module: `OrderManager` with 16 methods that each read the getters
of `Customer` in an `if` and a `? :`, `Checkout` and `Invoicing` with the same 14-line method, and `Quote` with that
method and renamed variables. GodClass prints:

```text
src/main/java/com/acme/legacy/OrderManager.java:3:	GodClass:	Possible God Class (WMC=64, ATFD=64, TCC=0.000%)
```

CPD with 50 tokens prints `Found a 14 line (91 tokens) duplication in the following files:`, then `Starting at line 7
of` and the absolute path of `Checkout` and of `Invoicing`, then the copied lines. With `--ignore-identifiers` it prints
`Found a 15 line (98 tokens) duplication` and lists `Quote` as well. With 100 tokens, the default of maven-pmd-plugin,
it finds nothing: a copied method of 14 lines is about 90 tokens.

Both commands exit with 4 when they find something and with 0 when not, so a script can stop on them.

## Limits

- **GodClass needs all three values.** The check takes each to its limit. A class with `WMC=48, ATFD=8` whose 4 methods
  share fields in 2 of their 6 pairs, a TCC of one third, is no god class; with 1 pair (`TCC=16.667%`) it is. The parts
  of the metrics test and the classes with the most dependencies find the large classes that GodClass lets through.
- **CPD finds copies, not knowledge.** In the sample of `knowledge.md` of the `clean-design-refactor` skill,
  `OrderService` and `Refunds` both decide `order.previousOrders() >= 3`, each in its own code: CPD finds nothing there,
  not even with `--ignore-identifiers`. The files that change together of step 3 and the search for status numbers of
  step 7 find such knowledge.
- **Kotlin:** on two copies of a Kotlin function, `pmd cpd --minimum-tokens 50 --language kotlin -d src/main/kotlin`
  prints `Found a 12 line (90 tokens) duplication`. Without `--language kotlin` it prints `No files to analyze` and
  exits with 0.
