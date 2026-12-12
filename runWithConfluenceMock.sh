#!/bin/bash

# Starts the Confluence API v2 mock (configured via the CPI_* environment variables also used by the integration tests),
# runs the given command against it and stops the mock again, also if the command fails. The request log of the mock is
# written to asciidoc-confluence-publisher-client/target/confluence-mock.log.
#
# Requires the test classes of asciidoc-confluence-publisher-client to be compiled (e.g. via ./mvnw install -DskipTests=true).
#
# usage: ./runWithConfluenceMock.sh <command> [<argument>...]

set -euo pipefail

if [ $# -eq 0 ]; then
  echo "usage: $0 <command> [<argument>...]" >&2
  exit 1
fi

cd "$(dirname "$0")"

clientModule=asciidoc-confluence-publisher-client
mockMainClass=org.sahli.asciidoc.confluence.publisher.client.mock.ConfluenceApiV2Mock
mockLog=${clientModule}/target/confluence-mock.log
mockClasspathFile=${clientModule}/target/confluence-mock.classpath
startupTimeoutInSeconds=60

./mvnw -q -nsu -B -pl ${clientModule} dependency:build-classpath -Dmdep.includeScope=test -Dmdep.outputFile=target/confluence-mock.classpath

# truncate log before starting the mock in the background, so that the startup check cannot see the log of a previous run
: > ${mockLog}
java -cp "${clientModule}/target/test-classes:${clientModule}/target/classes:$(cat ${mockClasspathFile})" ${mockMainClass} >> ${mockLog} 2>&1 &
mockPid=$!

stopMock() {
  kill ${mockPid} 2> /dev/null && wait ${mockPid} 2> /dev/null || true
  echo "confluence mock stopped"
}
trap stopMock EXIT

startupDeadline=$((SECONDS + startupTimeoutInSeconds))
until grep -q "Confluence API v2 mock started" ${mockLog}; do
  if ! kill -0 ${mockPid} 2> /dev/null; then
    echo "confluence mock failed to start:" >&2
    cat ${mockLog} >&2
    exit 1
  fi

  if ((SECONDS >= startupDeadline)); then
    echo "confluence mock did not start within ${startupTimeoutInSeconds} seconds:" >&2
    cat ${mockLog} >&2
    exit 1
  fi

  sleep 1
done

grep "Confluence API v2 mock started" ${mockLog}

"$@"
