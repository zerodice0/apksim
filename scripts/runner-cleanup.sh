#!/bin/bash
# Ends what a job left running on a self-hosted Mac (the last step of each job there, `if: always()`; docs/startup-gate.md,
# "A self-hosted Mac"): standbys, instances, background cache builds. Only processes whose command line names this job's
# checkout or temporary folder, never by name, which would match the user's own apksim. Then removes the links to the
# job's libraries from the temporary folder, and makes a read-only install writable so the runner can delete it.
set -u
: "${GITHUB_WORKSPACE:?}" "${RUNNER_TEMP:?}"
mine=" " pid=$$
while [[ -n "$pid" && "$pid" -gt 1 ]]; do mine+="$pid "; pid=$(ps -o ppid= -p "$pid" | tr -d ' '); done
ps -axww -o pid=,command= | while read -r pid command; do
  [[ "$command" == *"$GITHUB_WORKSPACE/"* || "$command" == *"$RUNNER_TEMP/"* ]] || continue
  [[ "$mine" == *" $pid "* ]] && continue
  echo "still running, killed: $pid ${command:0:200}"
  kill -KILL "$pid" 2>/dev/null || true
done
for link in "${TMPDIR:-/tmp}"/apksim-rt-*; do
  target="$(readlink "$link" 2>/dev/null || true)"
  [[ "$target" == "$GITHUB_WORKSPACE/"* || "$target" == "$RUNNER_TEMP/"* ]] && rm -f "$link"
done
chmod -R u+w "$RUNNER_TEMP" 2>/dev/null || true
