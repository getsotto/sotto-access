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

assert_usage_error() {
    local label="$1"
    shift
    local expected="Usage: $check_script <release-tag> <project-version>"
    local stdout_file stderr_file stdout_output stderr_output status
    stdout_file=$(mktemp "${TMPDIR:-/tmp}/check-release-tag-stdout.XXXXXX")
    stderr_file=$(mktemp "${TMPDIR:-/tmp}/check-release-tag-stderr.XXXXXX")

    echo "=== $label ==="
    set +e
    "$check_script" "$@" >"$stdout_file" 2>"$stderr_file"
    status=$?
    set -e

    stdout_output=$(cat "$stdout_file")
    stderr_output=$(cat "$stderr_file")
    rm -f "$stdout_file" "$stderr_file"

    if [ "$status" -ne 2 ]; then
        echo "FAIL: expected exit 2, got $status"
        echo "stdout: $stdout_output"
        echo "stderr: $stderr_output"
        exit 1
    fi
    if [ -n "$stdout_output" ]; then
        echo "FAIL: expected empty stdout, got: $stdout_output"
        exit 1
    fi
    if [ "$stderr_output" != "$expected" ]; then
        echo "FAIL: expected stderr '$expected', got '$stderr_output'"
        exit 1
    fi
    echo "PASS"
}

assert_usage_error "Test 4: zero arguments exits 2 with usage on stderr"
assert_usage_error "Test 5: one argument exits 2 with usage on stderr" "v0.2.0"
assert_usage_error "Test 6: extra argument exits 2 with usage on stderr" "v0.2.0" "0.2.0" "unexpected"

echo "=== All tests passed ==="
