#!/usr/bin/env bash
set -euo pipefail

sha=$(git rev-parse HEAD)
repo="repos/$GITHUB_REPOSITORY/actions"
run=$(gh api "$repo/workflows/build.yml/runs?branch=main&event=push&head_sha=$sha&status=success" \
  --jq '.workflow_runs[0].id // empty')
[[ -n "$run" ]] || exit 1

# Documentation-only pushes can have a green workflow with the matrix skipped.
gh api "$repo/runs/$run/jobs?per_page=100" | jq -e '
  any(.jobs[]; .name == "build (25)" and .conclusion == "success" and
      any(.steps[]; .name == "Build and Verify" and .conclusion == "success"))' > /dev/null
echo "Reusing checks from $GITHUB_SERVER_URL/$GITHUB_REPOSITORY/actions/runs/$run"
