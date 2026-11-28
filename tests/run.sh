#!/bin/sh
set -e
cd "$(dirname "$0")/.."
out=$(mktemp -d)
javac -d "$out" app/src/main/java/com/takasky85/gpstracker/core/*.java tests/CoreTest.java
java -ea -cp "$out" CoreTest "$@"
