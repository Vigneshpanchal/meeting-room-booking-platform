#!/usr/bin/env bash
# Build, test and demo the platform. Requires JDK 17+ only (no external libraries).
set -euo pipefail
cd "$(dirname "$0")"
rm -rf out && mkdir -p out/main out/test demo-output
javac -d out/main $(find src/main -name '*.java')
javac -cp out/main -d out/test $(find src/test -name '*.java')
echo "== tests ==";  java -cp out/main:out/test com.acme.facility.TestRunner | tee demo-output/test-results.txt
echo "== demo ==";   java -cp out/main com.acme.facility.app.Demo demo-output > demo-output/demo-output.txt
echo "Demo transcript and reports written to demo-output/"
