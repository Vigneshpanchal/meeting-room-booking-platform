#!/usr/bin/env bash
# Builds the project and starts the web interface at http://localhost:8080
set -euo pipefail
cd "$(dirname "$0")"
rm -rf out && mkdir -p out/main
javac -d out/main $(find src/main -name '*.java')
java -cp out/main com.acme.facility.web.WebServer "${1:-8080}"
