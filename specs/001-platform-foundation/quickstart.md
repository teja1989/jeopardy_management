# Quickstart: platform foundation (spec 001)

Everything a platform engineer runs for Phase 0, in order. Each step is safe to repeat.

## 0. Build the tools

```bash
mvn -B -f pom.xml -pl tools/platform-tools -am package -DskipTests
# -> tools/platform-tools/target/platform-tools-0.1.0-SNAPSHOT.jar
```

## 1. MongoDB collections and indexes

Run as a user with `createCollection` / `createIndex` on the `jeopardy` database, from the repository root:

```bash
MODE=apply  mongosh "$MONGODB_URI" --quiet --file db/mongo/jeopardy-schema.js   # creates what's missing
MODE=verify mongosh "$MONGODB_URI" --quiet --file db/mongo/jeopardy-schema.js   # read-only drift check
```

- **Apply** prints one line per collection or index it creates, then `{"mode":"apply","database":"jeopardy","changes":N}`. A second run prints `changes: 0`.
- **On a conflict** (exit 1), an index exists with the same name but different options. The script stops and names it, and changes nothing after that point. Decide by hand whether to drop and re-create it.
- **Verify** exits 1 and lists every missing, different or unexpected index. Run it after any manual change, and before each release.

On collections that already hold data, run apply in a quiet window, because index builds use I/O.

## 2. Jeopardy MSK topics

```bash
export KAFKA_BOOTSTRAP_SERVERS="b-1.<cluster>.kafka.<region>.amazonaws.com:9094,b-2...:9094"
export KAFKA_SECURITY_PROTOCOL=SSL
export KAFKA_SSL_TRUSTSTORE_CERTIFICATES="$(vault kv get -field=truststore-pem secret/jeopardy/prod/kafka)"

java -jar tools/platform-tools/target/platform-tools-0.1.0-SNAPSHOT.jar topics --file=infra/msk/topics.json --dry-run
java -jar tools/platform-tools/target/platform-tools-0.1.0-SNAPSHOT.jar topics --file=infra/msk/topics.json
```

| Exit | Meaning |
|---|---|
| 0 | Everything matches |
| 4 | Drift is left: dry-run creates, or a partition or config difference. The output says which flag fixes it (`--apply-config`, `--allow-partition-increase`). |
| 1 | The broker refused the request, for example for lack of permission |

The tool never deletes topics and never reduces partitions.

## 3. Vault

Follow [`deploy/vault/README.md`](../../deploy/vault/README.md):
1. Write the three policies.
2. Create the AppRoles.
3. Store the MSK CA certificate as PEM text and each app's MongoDB connection string.

## 4. MongoDB latency benchmark on Cloud Foundry (SC-003)

This measures the engine's exact transaction from your Cloud Foundry foundation to the enterprise MongoDB. It writes only to `jeopardy_bench`.

```bash
cf push -f tools/platform-tools/cf/manifest.yml          # pushes, doesn't start (task-only app)
cf set-env jeopardy-platform-tools MONGODB_URI "$(vault kv get -field=mongodb-uri secret/jeopardy/prod/engine)"
cf restage jeopardy-platform-tools

# Go/no-go run: the assumed peak (250/s) for 10 minutes
cf run-task jeopardy-platform-tools --name bench-250 -m 1G --command \
  'JAVA_HOME=$(ls -d /home/vcap/app/.java-buildpack/open_jdk_jre); $JAVA_HOME/bin/java -cp /home/vcap/app com.jeopardy.platform.PlatformTools bench --rate=250 --threads=48 --duration=600 --warmup=30'

# Headroom run: 1,000/s for 10 minutes
cf run-task jeopardy-platform-tools --name bench-1000 -m 1G --command \
  'JAVA_HOME=$(ls -d /home/vcap/app/.java-buildpack/open_jdk_jre); $JAVA_HOME/bin/java -cp /home/vcap/app com.jeopardy.platform.PlatformTools bench --rate=1000 --threads=96 --duration=600 --warmup=30 --cleanup=true'

cf logs jeopardy-platform-tools --recent | grep -E 'jeopardy-mongo-latency-bench|Jeopardy MongoDB latency'
cf unset-env jeopardy-platform-tools MONGODB_URI
```

The Java buildpack's JRE path can differ by buildpack version. If the task can't find `java`, run `cf ssh jeopardy-platform-tools -c 'ls /home/vcap/app/.java-buildpack'` once and adjust the path.

**Reading the result**
- One JSON line with `verdict`, `achievedRate`, `latencyMs` (p50/p95/p99/max), `committed`, `duplicatesSkipped`, `transientRetries`, `errors` and `consistency`.
- A readable summary on stderr.
- Exit codes:

  | Exit | Verdict |
  |---|---|
  | 0 | PASS |
  | 1 | FAIL (a threshold) or INTERRUPTED |
  | 2 | Configuration error, or the server isn't a replica set |
  | 3 | CONSISTENCY_FAILED |

**Go/no-go (SC-003)**
- **Go:** the 250/s run passes with p99 ≤ 50 ms.
- **Headroom target:** the 1,000/s run passes.

Record both JSON lines in [`research.md`](./research.md), section "SC-003 results". If 250/s fails, stop: the design needs revisiting before spec 002.
