#!/usr/bin/env bash
#
# Runs plugin addons' JVM unit tests (testDebugUnitTest). Publishes nothing (ADFA-7636).
#
# Usage:
#   ./scripts/test-plugins.sh                  # every plugin that has src/test
#   ./scripts/test-plugins.sh Python-Tools     # only these (directory name or path, any case)
#
# It uses the committed libs/, as scripts/build-plugins.sh does without --ref.
# A name that is a template is ignored, and an unknown name fails, as in
# build-plugins.sh. A named plugin without src/test fails, so a workflow that
# names a plugin can't pass by running no tests.
#
# Bash 3.2 compatible on purpose: macOS ships it. No mapfile.
#
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
NAMES=()

while [ $# -gt 0 ]; do
    case "$1" in
        -h|--help)
            sed -n '2,13p' "$0"
            exit 0
            ;;
        -*)
            echo "Error: unknown argument: $1" >&2
            exit 1
            ;;
        *)
            NAMES+=("$1")
            shift
            ;;
    esac
done

# ${NAMES[@]+...} because bash 3.2 treats an empty array as unset under set -u.
list="$(uv run --directory "$REPO_ROOT/tools/addons" addons --root "$REPO_ROOT" \
        discover --include-skipped --kind plugin ${NAMES[@]+"${NAMES[@]}"})"
if [ -z "$list" ]; then
    if [ "${#NAMES[@]}" -gt 0 ]; then
        echo "No plugin among: ${NAMES[*]}. Nothing to test."
        exit 0
    fi
    echo "Error: 'addons discover' found no plugins. Check that uv works and that tools/addons/skip.txt does not exclude everything." >&2
    exit 1
fi

tested=0
for plugin in $list; do
    if [ ! -d "$REPO_ROOT/$plugin/src/test" ]; then
        if [ "${#NAMES[@]}" -gt 0 ]; then
            echo "Error: $plugin has no src/test, so there is nothing to run." >&2
            exit 1
        fi
        echo "Skipping $plugin: no src/test."
        continue
    fi
    echo ""
    echo "→ $plugin"
    (
        cd "$REPO_ROOT/$plugin"
        # Newer plugins drop their per-plugin wrapper and use the repo-root gradlew.
        gradlew="./gradlew"
        [ -x "$gradlew" ] || gradlew="$REPO_ROOT/gradlew"
        "$gradlew" --console=plain testDebugUnitTest
    )
    tested=$((tested + 1))
done
if [ "$tested" -eq 0 ]; then
    echo "Error: no plugin has src/test, so no tests ran." >&2
    exit 1
fi
echo ""
echo "Unit tests passed in $tested plugin(s)."
