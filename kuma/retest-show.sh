#!/usr/bin/env bash
# Prints the answers of one retest session: kuma/retest-show.sh <label> <case>
set -euo pipefail
dir="kuma/results/retest/$1/$2"
for f in "$dir"/.kuma/runs/*/submissions/step-*.json; do
  echo "===== $1 $2 $(jq -r .input_id "$f")"
  jq -r .output "$f"
  echo
done
