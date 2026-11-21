#!/bin/sh
# Copyright 2026 3eAI Labs Ltd
# SPDX-License-Identifier: BUSL-1.1
# The NATS server and the engine program run together and stop together: when either stops, the other is
# stopped and the image exits, so that the deployment's runtime starts both again. ZOUMADI_START=broker-only starts the
# server alone, for a restore and to repair broker objects.
set -u

nats-server -c "${ZOUMADI_NATS_CONFIG}" &
server=$!
engine=""
asked=0

stop_both() {
  kill -TERM "$server" 2>/dev/null
  [ -n "$engine" ] && kill -TERM "$engine" 2>/dev/null
}
trap 'asked=1; stop_both' TERM INT

case "${ZOUMADI_START}" in
  broker-only)
    wait "$server"
    exit $?
    ;;
  engine)
    ;;
  *)
    echo "ZOUMADI_START must be engine or broker-only, not ${ZOUMADI_START}" >&2
    stop_both
    exit 2
    ;;
esac

# The engine runs in the product's language, English, whatever language the deployment's environment (LANG, LC_ALL,
# JAVA_TOOL_OPTIONS) or JAVA_OPTS give: Java takes the last of a setting, and the image's come after the deployment's.
java ${JAVA_OPTS:-} -Duser.language=en -Duser.country=US -jar /opt/zoumadi/zoumadi-engine.jar &
engine=$!

while kill -0 "$server" 2>/dev/null && kill -0 "$engine" 2>/dev/null; do
  sleep 1
done
stop_both
wait "$engine"
engine_exit=$?
wait "$server"
server_exit=$?

if [ "$asked" = 1 ]; then exit 0; fi
if [ "$engine_exit" != 0 ]; then exit "$engine_exit"; fi
if [ "$server_exit" != 0 ]; then exit "$server_exit"; fi
exit 1
