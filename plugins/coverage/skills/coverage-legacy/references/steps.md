# Coverage on legacy code, step by step

Each command ran on a sample Maven project with JaCoCo 0.8.16 on Java 25, with git and the `sed`, `awk`, `sort` and
`join` of macOS and of Ubuntu. Run them from the root of the module, or use the aggregate report
`report/target/site/jacoco-aggregate/jacoco.csv` for several modules.

## Rank the risky untested classes

Changes per class in the last year, times its missed lines:

```bash
# legacy: hotspots
git log --since=1.year --format= --name-only -- '*.java' '*.kt' \
  | sed -nE 's#.*src/main/(java|kotlin)/(.*)\.(java|kt)$#\2#p' | tr / . | LC_ALL=C sort | uniq -c \
  | awk '{print $2, $1}' > changes.txt
awk -F, 'NR > 1 {print $2 "." $3, $8}' target/site/jacoco/jacoco.csv | LC_ALL=C sort > missed.txt
LC_ALL=C join changes.txt missed.txt | awk '$3 > 0 {print $2 * $3, $1, $2, $3}' | sort -rn | head -20
```

Each line is the score, the class, its changes and its missed lines. On the sample, where `Shipping` changed three times
and `Untested` once:

```text
12 com.acme.shop.Shipping 3 4
2 com.acme.shop.Untested 1 2
```

The file name is the class name: a Kotlin file with functions at the top level is the class `ShippingKt` in the report,
and inner classes are left out.

## Stop the fall

Today's line coverage, rounded down to two digits:

```bash
# legacy: current
awk -F, 'NR > 1 {missed += $8; covered += $9} END {print int(100 * covered / (missed + covered)) / 100}' target/site/jacoco/jacoco.csv
```

On the sample it prints `0.25`. Put it into the rule of the whole bundle, and give new packages their own, higher
minimum:

```xml
<!-- legacy: rules -->
<rules>
  <rule>
    <element>BUNDLE</element>
    <limits>
      <limit>
        <counter>LINE</counter>
        <value>COVEREDRATIO</value>
        <minimum>0.25</minimum>
      </limit>
    </limits>
  </rule>
  <rule>
    <element>PACKAGE</element>
    <includes>
      <include>com.acme.shop.billing*</include>
    </includes>
    <limits>
      <limit>
        <counter>LINE</counter>
        <value>COVEREDRATIO</value>
        <minimum>0.80</minimum>
      </limit>
    </limits>
  </rule>
</rules>
```

The build passes on the sample. It fails with `Rule violated for bundle shop: lines covered ratio is 0.00, but expected
minimum is 0.25` when `ShippingTest` is deleted, and with `Rule violated for package com.acme.shop.billing: lines covered ratio
is 0.66, but expected minimum is 0.80` when a new class in `com.acme.shop.billing` has a test for one of its two
methods.

Raise the bundle minimum with the same command when coverage rises, in the same pull request as the tests.
