#!/usr/bin/env bash
# AAE runner (aae/dec03, read-only during the session). Prints burst_*, p95_ms_geomean, peak_heap_mb.
set -euo pipefail
cd "$(dirname "$0")/../cashu-mint-protocol"
mvn -q -o compile test-compile >/dev/null
[ -f target/aae.cp ] || mvn -q -o dependency:build-classpath -Dmdep.outputFile=target/aae.cp -Dmdep.includeScope=test >/dev/null
CP="target/classes:target/test-classes:$(cat target/aae.cp)"
java -Xms1g -Xmx1g -cp "$CP" xyz.tcheeric.cashu.mint.proto.tasks.MintBench 2>&1 | grep -E '^(burst_|p95_ms|peak_heap|ASSERTION)'
