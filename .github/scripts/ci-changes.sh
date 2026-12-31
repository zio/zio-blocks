#!/usr/bin/env bash
# Computes the changed-file list and coarse path flags for CI.
#
# Pull requests use a three-dot diff against the base SHA (merge-base
# semantics), matching GitHub's own path-filter behavior. Every other event and
# any failed or empty diff force a full run so required checks stay meaningful.
set -euo pipefail

workspace="${GITHUB_WORKSPACE:-$(pwd)}"
changed_file="$workspace/target/ci-changed-files.txt"
mkdir -p "$(dirname "$changed_file")"
: > "$changed_file"

full_run=true
event_name="${GITHUB_EVENT_NAME:-}"
base_sha="${PR_BASE_SHA:-}"

if [[ "$event_name" == "pull_request" && -n "$base_sha" ]]; then
  if git diff --name-only --no-renames "${base_sha}...HEAD" > "$changed_file" && [[ -s "$changed_file" ]]; then
    full_run=false
  fi
fi

if [[ "$full_run" == "true" ]]; then
  : > "$changed_file"
fi

{
  echo "ZIO_BLOCKS_FULL_RUN=$full_run"
  echo "ZIO_BLOCKS_CHANGED_FILES_FILE=$changed_file"
  echo "ZIO_BLOCKS_AFFECTED_FLAGS_FILE=$workspace/target/ci-affected-flags.env"
  echo "ZIO_BLOCKS_AFFECTED_EXAMPLES_FILE=$workspace/target/ci-affected-examples.txt"
} >> "$GITHUB_ENV"

if [[ "$full_run" == "true" ]]; then
  {
    echo "ZIB_RUN_LANDING=true"
    echo "ZIB_RUN_DOCS=true"
    echo "ZIB_RUN_EXAMPLES=true"
  } >> "$GITHUB_ENV"
  exit 0
fi

# Paths that cannot affect the Docusaurus docs/mdoc build or the fresh-website
# check. Anything not listed (modules, examples, docs, website, assets, build
# files, .github) keeps docs enabled.
DOCS_SKIP_RE='^(benchmarks/|async-benchmarks/|async-benchmarks-js/|http-model-benchmarks/|http-model-schema-benchmarks/|ringbuffer-benchmarks/|scope-benchmarks/|sql-benchmarks/|streams-benchmark/|telemetry-benchmarks/|scaladoc-check/|scaladoc-check-scala3/|scaladoc-check-jdk21/|scalaNextTests/|[^/]+\.md$|LICENSE$|\.gitignore$|\.git-blame-ignore-revs$|\.scalafmt\.conf$)'

# Paths that cannot affect the standalone example builds. Docs, website,
# assets and benchmarks do not feed published artifacts.
EXAMPLES_SKIP_RE='^(docs/|website/|assets/|benchmarks/|async-benchmarks/|async-benchmarks-js/|http-model-benchmarks/|http-model-schema-benchmarks/|ringbuffer-benchmarks/|scope-benchmarks/|sql-benchmarks/|streams-benchmark/|telemetry-benchmarks/|scaladoc-check/|scaladoc-check-scala3/|scaladoc-check-jdk21/|scalaNextTests/|[^/]+\.md$|LICENSE$|\.gitignore$|\.git-blame-ignore-revs$|\.scalafmt\.conf$)'

all_paths_match() {
  local regex="$1"
  local any=false
  local path
  while IFS= read -r path; do
    [[ -z "$path" ]] && continue
    any=true
    if ! grep -Eq "$regex" <<< "$path"; then
      return 1
    fi
  done < "$changed_file"
  [[ "$any" == "true" ]]
}

if all_paths_match "$DOCS_SKIP_RE"; then docs=false; else docs=true; fi
if all_paths_match "$EXAMPLES_SKIP_RE"; then examples=false; else examples=true; fi
if grep -Eq '^(docs/|website/|assets/)' "$changed_file"; then landing=true; else landing=false; fi

{
  echo "ZIB_RUN_LANDING=$landing"
  echo "ZIB_RUN_DOCS=$docs"
  echo "ZIB_RUN_EXAMPLES=$examples"
} >> "$GITHUB_ENV"
