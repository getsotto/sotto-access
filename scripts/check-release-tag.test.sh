#!/usr/bin/env bash

check_script="scripts/check-release-tag.sh"

echo "=== Test 1: v0.1.0 with 0.1.0 exits 0 ==="
set +e
result=$("$check_script" "v0.1.0" "0.1.0" 2>&1)
status=$?
set -e
if [ "$status" -ne 0 ]; then
    echo "FAIL: expected exit 0, got $status"
    echo "output: $result"
    exit 1
fi
echo "PASS"

echo "=== Test 2: v0.1.1 with 0.1.0 exits 1, output contains v0.1.1 and v0.1.0 ==="
set +e
result=$("$check_script" "v0.1.1" "0.1.0" 2>&1)
status=$?
set -e
if [ "$status" -ne 1 ]; then
    echo "FAIL: expected exit 1, got $status"
    exit 1
fi
if [[ "$result" != *"v0.1.1"* ]]; then
    echo "FAIL: output missing v0.1.1"
    echo "output: $result"
    exit 1
fi
if [[ "$result" != *"v0.1.0"* ]]; then
    echo "FAIL: output missing v0.1.0"
    echo "output: $result"
    exit 1
fi
echo "PASS"

echo "=== Test 3: v0.1 with 0.1.0 exits 1, output contains v0.1 and vMAJOR.MINOR.PATCH ==="
set +e
result=$("$check_script" "v0.1" "0.1.0" 2>&1)
status=$?
set -e
if [ "$status" -ne 1 ]; then
    echo "FAIL: expected exit 1, got $status"
    exit 1
fi
if [[ "$result" != *"v0.1"* ]]; then
    echo "FAIL: output missing v0.1"
    echo "output: $result"
    exit 1
fi
if [[ "$result" != *"vMAJOR.MINOR.PATCH"* ]]; then
    echo "FAIL: output missing vMAJOR.MINOR.PATCH"
    echo "output: $result"
    exit 1
fi
echo "PASS"

echo "=== All tests passed ==="