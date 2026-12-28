#!/usr/bin/env bash
# Coverage floor over all modules together, read from the aggregate JaCoCo report.
#
# jacoco-maven-plugin 0.8.15 checks one module at a time and has no goal that
# checks the output of report-aggregate, so this script sums its CSV.
#
# Usage: scripts/check-aggregate-coverage.sh <jacoco.csv> <floor>
#   floor  minimum percentage of covered lines, for example 70
#
# Exit codes: 0 at or above the floor, 1 below it, 2 no usable report or wrong usage.
set -euo pipefail

csv="${1:-}"
floor="${2:-}"

if [[ $# -ne 2 || ! "$floor" =~ ^[0-9]+(\.[0-9]+)?$ ]]; then
  echo "usage: ${0##*/} <jacoco.csv> <floor, for example 70>" >&2
  exit 2
fi
if [[ ! -s "$csv" ]]; then
  echo "coverage report missing or empty: $csv" >&2
  exit 2
fi

# Columns are found by name. A row without numbers in them counts as no report, never as zero lines missed.
if ! totals="$(awk -F, '
    NR == 1 { for (i = 1; i <= NF; i++) column[$i] = i; m = column["LINE_MISSED"]; c = column["LINE_COVERED"]; next }
    !m || !c || $m !~ /^[0-9]+$/ || $c !~ /^[0-9]+$/ { bad = 1; exit }
    { missed += $m; covered += $c }
    END { if (bad || missed + covered == 0) exit 1; print covered, missed + covered }' "$csv")"; then
  echo "no line counts in the coverage report: $csv" >&2
  exit 2
fi
read -r covered total <<<"$totals"

# The percentage is truncated, so a build just below the floor never prints the floor itself.
awk -v covered="$covered" -v total="$total" -v floor="$floor" 'BEGIN {
    printf "Aggregate line coverage: %.2f%% (%d of %d lines), floor %s%%\n",
        int(10000 * covered / total) / 100, covered, total, floor
    exit (100 * covered < floor * total)
}'
