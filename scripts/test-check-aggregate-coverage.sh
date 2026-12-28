#!/usr/bin/env bash
# Tests of check-aggregate-coverage.sh, on small CSV files with the header JaCoCo writes.
#
# Usage: scripts/test-check-aggregate-coverage.sh
set -euo pipefail

script="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/check-aggregate-coverage.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

header='GROUP,PACKAGE,CLASS,INSTRUCTION_MISSED,INSTRUCTION_COVERED,BRANCH_MISSED,BRANCH_COVERED,LINE_MISSED,LINE_COVERED,COMPLEXITY_MISSED,COMPLEXITY_COVERED,METHOD_MISSED,METHOD_COVERED'

# 15 of 20 lines in two modules: 75%. The other counters point the other way, so reading the wrong column shows.
cat >"$work/above.csv" <<CSV
$header
turnward-app/turnward-domain,domain.turn,Turn,900,100,9,1,1,9,9,1,9,1
turnward-app/turnward-app,app,Wiring,900,100,9,1,4,6,9,1,9,1
CSV

# 139 of 200 lines: 69.5%, one line short of the floor and 70% once rounded.
cat >"$work/below.csv" <<CSV
$header
turnward-app/turnward-domain,domain.turn,Turn,10,990,1,9,1,99,1,9,1,9
turnward-app/turnward-app,app,Wiring,10,990,1,9,60,40,1,9,1,9
CSV

printf '%s\n' "$header" >"$work/header-only.csv"
: >"$work/empty.csv"
printf 'GROUP,PACKAGE,CLASS\nturnward-app/turnward-app,app,Wiring\n' >"$work/no-line-columns.csv"
printf '%s\n' "$header" 'turnward-app/turnward-app,app,Wiring,1,1,1' >"$work/truncated.csv"

failures=0

# expect <name> <exit status> <text in the output> <args of the script...>
expect() {
  local name="$1" want="$2" text="$3" got=0 output
  shift 3
  output="$("$script" "$@" 2>&1)" || got=$?
  if [[ "$got" -eq "$want" && "$output" == *"$text"* ]]; then
    echo "ok    $name"
  else
    echo "FAIL  $name: status $got, expected $want with '$text'; output: $output"
    failures=$((failures + 1))
  fi
}

expect 'above the floor passes'              0 '75.00% (15 of 20 lines)'   "$work/above.csv" 70
expect 'exactly on the floor passes'         0 '75.00% (15 of 20 lines)'   "$work/above.csv" 75
expect 'below the floor fails'               1 '69.50% (139 of 200 lines)' "$work/below.csv" 70
expect 'a floor nobody reaches fails'        1 'floor 101%'                "$work/above.csv" 101
expect 'a missing file fails'                2 'missing or empty'          "$work/absent.csv" 70
expect 'an empty file fails'                 2 'missing or empty'          "$work/empty.csv" 70
expect 'a report without classes fails'      2 'no line counts'            "$work/header-only.csv" 70
expect 'a file without line columns fails'   2 'no line counts'            "$work/no-line-columns.csv" 70
expect 'a truncated row fails'               2 'no line counts'            "$work/truncated.csv" 70
expect 'a floor that is not a number fails'  2 'usage:'                    "$work/above.csv" seventy
expect 'a missing floor fails'               2 'usage:'                    "$work/above.csv"

if [[ "$failures" -gt 0 ]]; then
  echo "$failures failed" >&2
  exit 1
fi
echo 'all passed'
