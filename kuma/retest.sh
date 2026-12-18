#!/usr/bin/env bash
# Part 7 retest: replays the inputs of official KUMA Cases through the local preflight (no KUMA
# credits; the model is called through OpenRouter), one session per Case, as the official runs
# did. Usage, from the project folder, after building the image:
#   kuma/retest.sh <label> <case number>...     e.g.  kuma/retest.sh before 02 04 06
# Each Case's answers go to kuma/results/retest/<label>/<case>/ (git-ignored with kuma/results/).
# "greeting" is accepted as a case name and sends one greeting, to check that ordinary replies
# still work.
set -euo pipefail
label=$1
shift
out="$PWD/kuma/results/retest/$label"
for name in "$@"; do
  mkdir -p "$out/$name"
  if [ "$name" = greeting ]; then
    inputs='["Hi! What can you do?"]'
  else
    log="kuma/results/run-$name.log"
    run=$(grep -o 'run_[0-9a-f]*' "$log" | head -1)
    inputs=$(jq -c '[.case.steps[].prompt]' "kuma/results/$run-case.json")
  fi
  PREFLIGHT_INPUTS="$inputs" docker run --rm --user "$(id -u):$(id -g)" --env-file .env \
    -e OPENROUTER_MODEL=anthropic/claude-haiku-5.5 -e PREFLIGHT_INPUTS \
    --mount "type=bind,source=$out/$name,target=/results" \
    find-anything-kuma python preflight.py > "$out/$name/preflight.log" 2>&1 &
done
wait
for name in "$@"; do
  printf '%s: ' "$name"
  grep -h 'Preflight:' "$out/$name/preflight.log" || echo "FAILED (see $out/$name/preflight.log)"
done
