#!/usr/bin/env bash
set -e
CMD=$( [ -x "./gradlew" ] && echo "./gradlew" || echo "gradle" )
$CMD "${1:-assembleDebug}"
