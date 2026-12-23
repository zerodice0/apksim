#!/bin/bash
# Ends what a job left running on a self-hosted Mac (the last step of each job there, `if: always()`; docs/startup-gate.md,
# "A self-hosted Mac"): standbys, instances, background cache builds. Only processes whose program, or a shell's or
# Python's script, is in this job's checkout or temporary folder: never by name, which would match the user's own apksim,
# and not for a path among other arguments, which the user's editor or agent may have. A killed standby's socket and pid
# file go too, so that no later --stop-standbys signals whoever got its PID. Then removes the links to the job's
# libraries from the temporary folder, and makes a read-only install writable so the runner can delete it.
set -u
: "${GITHUB_WORKSPACE:?}" "${RUNNER_TEMP:?}"
mine=" " pid=$$
while [[ -n "$pid" && "$pid" -gt 1 ]]; do mine+="$pid "; pid=$(ps -o ppid= -p "$pid" | tr -d ' '); done
in_job() { [[ "$1" == "$GITHUB_WORKSPACE/"* || "$1" == "$RUNNER_TEMP/"* ]]; }
ps -axww -o pid=,command= | while read -r pid command; do
  program="${command%% *}" script=""
  case "${program##*/}" in bash | sh | [Pp]ython*) script="${command#* }" ;; esac
  in_job "$command" || in_job "$script" || continue
  [[ "$mine" == *" $pid "* ]] && continue
  echo "still running, killed: $pid ${command:0:200}"
  kill -KILL "$pid" 2>/dev/null || continue
  for claim in "${TMPDIR:-/tmp}"/apksim-standby-*.sock.pid; do
    owner=""
    { read -r owner < "$claim"; } 2>/dev/null || true
    [[ "$owner" != "$pid" ]] || rm -f "${claim%.pid}" "$claim"
  done
done
for link in "${TMPDIR:-/tmp}"/apksim-rt-*; do
  target="$(readlink "$link" 2>/dev/null || true)"
  [[ "$target" == "$GITHUB_WORKSPACE/"* || "$target" == "$RUNNER_TEMP/"* ]] && rm -f "$link"
done
chmod -R u+w "$RUNNER_TEMP" 2>/dev/null || true
