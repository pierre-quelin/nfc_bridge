#!/usr/bin/env bash
set -e
./gradlew "${1:-assembleDebug}"
