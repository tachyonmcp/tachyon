#!/usr/bin/env bash
# Exercise workflow decisions without network access, signing or publishing.
set -euo pipefail
export RUNNER_TEMP
RUNNER_TEMP=$(mktemp -d)
trap 'rm -f "$RUNNER_TEMP/changed-paths"; rmdir "$RUNNER_TEMP"' EXIT

git() {
  case "$1" in
    diff) printf '%s\0' "${paths[@]}" ;;
    rev-parse) echo test-sha ;;
  esac
}

scope() {
  local expected=$1 paths=("${@:2}")
  [[ $(source .github/scripts/build-scope.sh base) == "$expected" ]]
}
scope $'full=false\nexamples=false\ndocs=false' specs/a .llm-wiki/b
scope $'full=false\nexamples=false\ndocs=true' docs/a
scope $'full=false\nexamples=true\ndocs=true' examples/a
scope $'full=true\nexamples=false\ndocs=true' docs/a pom.xml
[[ $(source .github/scripts/build-scope.sh '') == full=true* ]]

export GITHUB_REPOSITORY=owner/repo GITHUB_SERVER_URL=https://github.com
gh() {
  case "$2" in
    'repos/owner/repo/actions/workflows/build.yml/runs?branch=main&event=push&head_sha=test-sha&status=success') echo 42 ;;
    'repos/owner/repo/actions/runs/42/jobs?per_page=100') echo "$jobs" ;;
    *) return 1 ;;
  esac
}
export -f git gh
export jobs='{"jobs":[{"name":"build (25)","conclusion":"success","steps":[{"name":"Build and Verify","conclusion":"success"}]}]}'
bash .github/scripts/verified-main.sh > /dev/null
for jobs in '{"jobs":[]}' "${jobs//success/skipped}" 'invalid'; do
  if bash .github/scripts/verified-main.sh 2>/dev/null; then exit 1; fi
done

for mode in false true; do
  plan=$(make -n deploy PUBLISH=false VERIFIED_MAIN="$mode")
  [[ $plan == *-DskipPublishing=true* && $plan != *-DskipTests* ]]
  if [[ $mode == true ]]; then
    [[ $plan == *-Dspotbugs.skip=true* && $plan != *release,lint* ]]
  else
    [[ $plan == *release,lint* && $plan == *-Drevapi.skip=false* ]]
  fi
done
