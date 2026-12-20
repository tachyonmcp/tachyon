#!/usr/bin/env bash
set -euo pipefail

full=false
examples=false
docs=false
if [[ -z ${1:-} ]] || ! git diff --no-renames --name-only -z "$1" HEAD > "$RUNNER_TEMP/changed-paths"; then
  full=true
else
  while IFS= read -r -d '' path; do
    case "$path" in
      .llm-wiki/*|specs/*) ;;
      docs/*) docs=true ;;
      examples/*) examples=true; docs=true ;;
      *) full=true; break ;;
    esac
  done < "$RUNNER_TEMP/changed-paths"
fi

echo "full=$full"
echo "examples=$examples"
echo "docs=$docs"
