#!/bin/bash
# Script to run MCP conformance tests for the Kotlin SDK.
#
# Usage: ./conformance-test/run-conformance.sh <command> [extra-args...]
# Commands: list | server | client | client-auth | server-modern | client-modern | server-card | all

set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" || exit 1; pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." || exit 1; pwd)"

CONFORMANCE_VERSION="0.1.16"
MODERN_CONFORMANCE_VERSION="0.2.0-alpha.12"
MODERN_SPEC_VERSION="2026-07-28"
# modelcontextprotocol/conformance#605: remove the source pin when a release includes the scenario.
SERVER_CARD_CONFORMANCE_REVISION="057e2a560ca3a0086e458983bef9be5f013a3d04"
PORT="${MCP_PORT:-3001}"
SERVER_URL="http://localhost:${PORT}/mcp"
MODERN_SERVER_URL="http://localhost:${PORT}/stateless/mcp"
MODERN_BASELINE="$SCRIPT_DIR/conformance-baseline-$MODERN_SPEC_VERSION.yml"
RESULTS_DIR="$SCRIPT_DIR/results"
SERVER_DIST="$SCRIPT_DIR/build/install/conformance-test/bin/conformance-test"
CLIENT_DIST="$SCRIPT_DIR/build/install/conformance-test/bin/conformance-client"

SERVER_PID=""

# shellcheck disable=SC2317
cleanup() {
    if [ -n "$SERVER_PID" ] && kill -0 "$SERVER_PID" 2>/dev/null; then
        echo "Stopping server (PID: $SERVER_PID)..."
        kill "$SERVER_PID" 2>/dev/null || true
        wait "$SERVER_PID" 2>/dev/null || true
    fi
}
trap cleanup EXIT

build() {
    echo "Building conformance-test distributions..."
    cd "$PROJECT_ROOT" || return 1
    ./gradlew :conformance-test:installDist --quiet || return 1
    cd "$SCRIPT_DIR" || return 1
    echo "Build complete."
}

start_server() {
    echo "Starting conformance server on port $PORT..."
    MCP_PORT="$PORT" "$SERVER_DIST" &
    SERVER_PID=$!

    echo "Waiting for server to be ready..."
    local retries=0
    local max_retries=30
    while ! curl -s -o /dev/null "$SERVER_URL" 2>&1; do
        retries=$((retries + 1))
        if [ "$retries" -ge "$max_retries" ]; then
            echo "ERROR: Server failed to start after $max_retries attempts"
            return 1
        fi
        sleep 0.5
    done
    echo "Server is ready (PID: $SERVER_PID)."
}

stop_server() {
    if [ -n "$SERVER_PID" ] && kill -0 "$SERVER_PID" 2>/dev/null; then
        echo "Stopping server (PID: $SERVER_PID)..."
        kill "$SERVER_PID" 2>/dev/null || true
        wait "$SERVER_PID" 2>/dev/null || true
        SERVER_PID=""
    fi
}

run_list_scenarios() {
    local output_dir="$RESULTS_DIR/list"
    mkdir -p "$output_dir"
    echo ""
    echo "=========================================="
    echo "  List Available Scenarios"
    echo "=========================================="
    local rc=0
    npx "@modelcontextprotocol/conformance@$CONFORMANCE_VERSION" list \
        "$@" > "$output_dir/scenarios.txt" || rc=$?

    cat "$output_dir/scenarios.txt"
    return $rc
}

run_server_suite() {
    local output_dir="$RESULTS_DIR/server"
    mkdir -p "$output_dir"
    echo ""
    echo "=========================================="
    echo "  Running SERVER conformance tests"
    echo "=========================================="
    start_server || return 1
    local rc=0
    npx "@modelcontextprotocol/conformance@$CONFORMANCE_VERSION" server \
        --url "$SERVER_URL" \
        --output-dir "$output_dir" \
        --expected-failures "$SCRIPT_DIR/conformance-baseline.yml" \
        "$@" || rc=$?
    stop_server
    return $rc
}

run_client_suite() {
    local output_dir="$RESULTS_DIR/client"
    mkdir -p "$output_dir"
    echo ""
    echo "=========================================="
    echo "  Running CLIENT conformance tests"
    echo "=========================================="
    local scenarios=("initialize" "tools_call" "elicitation-sep1034-client-defaults" "sse-retry")
    local rc=0
    for scenario in "${scenarios[@]}"; do
        npx "@modelcontextprotocol/conformance@$CONFORMANCE_VERSION" client \
            --command "$CLIENT_DIST" \
            --scenario "$scenario" \
            --output-dir "$output_dir" \
            --expected-failures "$SCRIPT_DIR/conformance-baseline.yml" \
            "$@" || rc=$?
    done
    return $rc
}

run_client_auth_suite() {
    local output_dir="$RESULTS_DIR/client-auth"
    mkdir -p "$output_dir"
    echo ""
    echo "=========================================="
    echo "  Running CLIENT (auth) conformance tests"
    echo "=========================================="
    local rc=0
    npx "@modelcontextprotocol/conformance@$CONFORMANCE_VERSION" client \
        --command "$CLIENT_DIST" \
        --suite auth \
        --output-dir "$output_dir" \
        --expected-failures "$SCRIPT_DIR/conformance-baseline.yml" \
        "$@" || rc=$?

    local extra_scenarios=("auth/client-credentials-jwt" "auth/client-credentials-basic" "auth/cross-app-access-complete-flow")
    for scenario in "${extra_scenarios[@]}"; do
        npx "@modelcontextprotocol/conformance@$CONFORMANCE_VERSION" client \
            --command "$CLIENT_DIST" \
            --scenario "$scenario" \
            --output-dir "$output_dir" \
            --expected-failures "$SCRIPT_DIR/conformance-baseline.yml" \
            "$@" || rc=$?
    done
    return $rc
}

run_server_modern_suite() {
    local output_dir="$RESULTS_DIR/server-modern"
    mkdir -p "$output_dir"
    echo ""
    echo "=========================================="
    echo "  Running SERVER conformance tests ($MODERN_SPEC_VERSION)"
    echo "=========================================="
    start_server || return 1
    local rc=0
    npx "@modelcontextprotocol/conformance@$MODERN_CONFORMANCE_VERSION" server \
        --url "$MODERN_SERVER_URL" \
        --suite all \
        --spec-version "$MODERN_SPEC_VERSION" \
        --output-dir "$output_dir" \
        --expected-failures "$MODERN_BASELINE" \
        "$@" || rc=$?
    stop_server
    return $rc
}

run_client_modern_suite() {
    local output_dir="$RESULTS_DIR/client-modern"
    mkdir -p "$output_dir"
    echo ""
    echo "=========================================="
    echo "  Running CLIENT conformance tests ($MODERN_SPEC_VERSION)"
    echo "=========================================="
    local rc=0
    npx "@modelcontextprotocol/conformance@$MODERN_CONFORMANCE_VERSION" client \
        --command "$CLIENT_DIST" \
        --suite all \
        --spec-version "$MODERN_SPEC_VERSION" \
        --output-dir "$output_dir" \
        --expected-failures "$MODERN_BASELINE" \
        "$@" || rc=$?
    return $rc
}

run_server_card_suite() {
    local output_dir
    local runner_dir="$SCRIPT_DIR/build/server-card-runner/$SERVER_CARD_CONFORMANCE_REVISION"
    mkdir -p "$RESULTS_DIR/server-card" "$runner_dir" || return 1
    output_dir="$(mktemp -d "$RESULTS_DIR/server-card/run.XXXXXX")" || return 1
    curl -fsSL "https://codeload.github.com/modelcontextprotocol/conformance/tar.gz/$SERVER_CARD_CONFORMANCE_REVISION" \
        | tar -xz --strip-components=1 -C "$runner_dir" || return 1
    (cd "$runner_dir" && npm ci --no-audit --no-fund) || return 1
    start_server || return 1
    local rc=0
    node "$runner_dir/dist/index.js" server \
        --url "$MODERN_SERVER_URL" \
        --scenario sep-2127-server-card \
        --output-dir "$output_dir" \
        "$@" || rc=$?
    stop_server
    if [ "$rc" -ne 0 ]; then
        return "$rc"
    fi
    # An unserved card is optional to the runner: a fully skipped scenario exits successfully.
    node --input-type=module - "$output_dir" <<'JS'
import { readdirSync, readFileSync } from 'node:fs';
import { join } from 'node:path';

const directory = process.argv[2];
const result = readdirSync(directory).find(name => name.startsWith('server-sep-2127-server-card-'));
const checks = result ? JSON.parse(readFileSync(join(directory, result, 'checks.json'), 'utf8')) : [];
const cardChecks = checks.filter(check => check.id.startsWith('sep-2127-'));
const passed = cardChecks.filter(check => check.status === 'SUCCESS').length;
console.log(`Server Card checks: ${passed}/${cardChecks.length} passed`);
if (!cardChecks.length || passed !== cardChecks.length) process.exitCode = 1;
JS
}

# ============================================================================
# Main
# ============================================================================

COMMAND="${1:-}"
shift 2>/dev/null || true

if [ -z "$COMMAND" ]; then
    echo "Usage: $0 <command> [extra-args...]"
    echo "Commands: list | server | client | client-auth | server-modern | client-modern | server-card | all"
    exit 1
fi

build || exit 1

EXIT_CODE=0

case "$COMMAND" in
    list)
        run_list_scenarios "$@" || EXIT_CODE=1
        ;;
    server)
        run_server_suite "$@" || EXIT_CODE=1
        ;;
    client)
        run_client_suite "$@" || EXIT_CODE=1
        ;;
    client-auth)
        run_client_auth_suite "$@" || EXIT_CODE=1
        ;;
    server-modern)
        run_server_modern_suite "$@" || EXIT_CODE=1
        ;;
    client-modern)
        run_client_modern_suite "$@" || EXIT_CODE=1
        ;;
    server-card)
        run_server_card_suite "$@" || EXIT_CODE=1
        ;;
    all)
        run_server_suite "$@" || EXIT_CODE=1
        run_client_suite "$@" || EXIT_CODE=1
        run_client_auth_suite "$@" || EXIT_CODE=1
        run_server_modern_suite "$@" || EXIT_CODE=1
        run_client_modern_suite "$@" || EXIT_CODE=1
        run_server_card_suite "$@" || EXIT_CODE=1
        ;;
    *)
        echo "Unknown command: $COMMAND"
        echo "Commands: list | server | client | client-auth | server-modern | client-modern | server-card | all"
        exit 1
        ;;
esac

echo ""
echo "=========================================="
echo "  Results saved to: $RESULTS_DIR"
echo "=========================================="

exit $EXIT_CODE
