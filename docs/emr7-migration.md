# Runbook: moving the batch job to EMR 7 (Java 17, Spark 3.5, Scala 2.12, HBase 2.x)

Status (2026-11-30): **a draft cut-over PR (branch `cutover/emr7`) has applied this runbook to EMR 7.14.0.** It must NOT
be merged before the cluster is on EMR 7: after it, the build targets Spark 3.5 and an HBase 2 client, which the current
cluster (EMR 5.36: Java 8, Spark 2.4.8, Scala 2.11, Hadoop 2.10.1, HBase 1.4.13) cannot run. Until then `main` still
targets the old cluster and holds the opt-in profiles (`hbase-2`, `spark-3`, `emr7`) and CI jobs described below. A Spark 3 jar cannot run on that cluster, and an HBase 2 client cannot talk to
its HBase 1.4 server. This file says what to do on the day the cluster moves. Nothing here changes the cluster itself:
that is a decision and a job for its owners.

## What is already proven (CI, on a GitHub runner)

| Check (required on `main`) | What it proves |
|---|---|
| `test` | The shipping build: JDK 8, Spark 2.4.8, Scala 2.11, HBase 1.4.13 client |
| `java-compat (JDK 11)` and `(JDK 17)` | `common` and `workflow-app` run on JDK 11 and 17 (compiled with `--release 8`) |
| `integration (real HBase and Spark)` | The repository tests and the real Spark job against a real HBase 1.4 (the shipping stack) |
| `integration-hbase2 (HBase 2.5 client, 2.x server)` | The HBase 2.5 client, with Spark 2.4, against an HBase 2.1.3 server (`-Phbase-2`) |
| `target-stack-jdk17 (JDK 17, Spark 3.5, Scala 2.12, HBase 2.5 client)` | The whole target stack on JDK 17: `spark-job` unit tests, then the real batch path (`-Phbase-2,spark-3`) |

Not proven: anything on a real EMR 7 cluster. The CI HBase server is 2.1.3 and Spark runs in `local[2]`.

## Pitfalls already measured (do not rediscover them)

1. **A 2.x HBase client cannot talk to an HBase 1.x server.** Every RPC is closed by the server; HBase's own
   compatibility rules do not cover it. So the cluster's HBase must be 2.x **before or together with** the client.
2. **Spark 3 silently reads no HBase rows** unless `spark.hadoopRDD.ignoreEmptySplits=false`: Spark 3 defaults it to
   true and drops splits of length 0, and HBase reports memstore-only regions as length 0 (JAVAPOC-20). `SalesAggregator`
   sets it; keep it. Symptom of a regression: the job exits cleanly and writes 0 aggregate rows.
3. **The HBase 2.5 client needs ZooKeeper 3.5+** (`ZKClientConfig`); Spark 2.4 brings 3.4.6. The `hbase-2` profile pins
   3.5.7. On the cluster Spark supplies its own ZooKeeper: **check which version and which jar wins** (the fat jar
   bundles HBase and its ZooKeeper; Spark's own classpath may win).
4. **`TableInputFormat` moved to `hbase-mapreduce`** in HBase 2 (added to `spark-job` by the `hbase-2` profile).
5. **Switching profiles in one working copy needs `mvn clean`** in `common` and `spark-job`: classes compiled against
   HBase 1.4 give `NoSuchMethodError` (for example `Admin.createTable(HTableDescriptor, byte[][])`) on HBase 2.
6. **Spark inside tests on JDK 17 needs `--add-opens` flags** (the `jdk9-add-opens` profile). A cluster's own Spark
   launcher adds them.
7. **HBase 2 on a local filesystem needs `hbase.unsafe.stream.capability.enforce=false`** (only for the Docker test
   server, `docker/local/hbase2-server-site.xml`).
8. **HBase's Java 17 support is "preliminary"** in its own support matrix (EMR 7.0's HBase supports Java 8 and 11). The
   job is only an HBase *client* and Spark runs on 17 on EMR 7, so this is a note, not a blocker: check the release
   notes of the EMR release chosen.

## Before the cut-over: confirm, do not assume

From the AWS EMR release guide for the chosen release (EMR 7.0 lists Spark 3.5.0, HBase 2.4.17; 7.14 lists Spark 3.5.8
and HBase 2.6.4), write down: Spark, **Scala**, **Hadoop**, **HBase server**, **ZooKeeper**, the default Java, and the
Java each application supports. Then compare with the profile pins in the root `pom.xml`:

| Property | Pin in the profile today | Set it to the cluster's |
|---|---|---|
| `spark.version` (`spark-3`) | 3.5.5 | cluster Spark (`provided`, so it must match) |
| `scala.version`, `scala.binary.version` | 2.12.18, 2.12 | cluster Scala (EMR's Spark 3.5 builds use 2.12) |
| `hadoop.version` (`spark-3`) | 3.3.6 | cluster Hadoop (`provided`) |
| `hbase.version` (`hbase-2`) | 2.5.10 | a 2.x client that works with the cluster's HBase server (same major) |
| `zookeeper.version` (`hbase-2`) | 3.5.7 | what pitfall 3 shows works on the cluster |

## The change on the day (one PR, merged together with the settings change below)

1. **`pom.xml`**: move the properties of the `hbase-2` and `spark-3` profiles into the top `<properties>` and delete
   the two profiles. Optionally keep an `emr5` profile with the old values to rebuild the old jar.
2. **`spark-job/pom.xml`**: move the `hbase-mapreduce` and `zookeeper` dependencies out of the `hbase-2` profile into
   `<dependencies>`. Keep `jdk9-add-opens`.
3. **`scripts/integration-test.sh`**: make the default HBase line the 2.x server (`HBASE_LINE` default 2) and drop the
   `SPARK3` switch. Make `docker/local/docker-compose.yml` use an HBase 2.x image (see
   `docker-compose-hbase2.yml`) and update `docker/Dockerfile`, which downloads Spark 2.4.8, to the Spark 3.5 build.
4. **`.github/workflows/ci.yml`**: fold the jobs together: `test` becomes the target stack; `integration` runs against
   the 2.x server; delete `integration-hbase2`, `target-stack-jdk17` and `spark-java-compat`; put `spark-job` into
   `java-compat`; decide whether `test` should now run on JDK 17.
5. **Branch protection on `main`, at the same moment**: the required check names change with the jobs. Update the
   required contexts together with the merge, or every PR waits for a check that never reports. A person with admin
   rights does this (`gh api -X PUT repos/<repo>/branches/main/protection ...`).
6. **README section 9 and `AGENTS.md`**: Java target, Spark and Scala versions, the `ignoreEmptySplits` note.

Decide separately: compile for Java 17 (`<java.version>`) or keep `--release 8`. EMR 7 runs Corretto 17 by default, so
either works; `--release 8` keeps the option to run the same jar on both.

## Test and roll back

1. **Tag before you start** (for example `emr5-final` on the last commit that targets EMR 5.36) so the old jar can be
   rebuilt: `git checkout emr5-final && mvn -B package`.
2. **Staging first**: run the real batch (CSV, ingest, Spark job, approval, report) on an EMR 7 staging cluster against a
   copy of the data. Check the aggregate row counts against the old cluster for the same business date (pitfall 2).
3. **Rollback** is the old cluster and the old jar. Keep the EMR 5.36 cluster until a full business cycle has passed.

## Unknown today

The cluster's real versions (see the table); whether the fat jar's bundled ZooKeeper or Spark's wins on the cluster;
the cluster's HBase hardware, security and Kerberos settings (the tests use a local, unauthenticated HBase); EMR 6.x
(not checked); whether Spark 4 (Scala 2.13, Java 17 minimum) is wanted later.
