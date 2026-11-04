#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")"
if [ ! -f target/telemetry-simulator-1.0.0.jar ]; then
  mvn -q -DskipTests package
fi
exec java -jar target/telemetry-simulator-1.0.0.jar "$@"
