set -euo pipefail
for attempt in {1..60}; do
  state=$(gh run view 47093765019 --json status,conclusion --jq 'if .status == "completed" then .conclusion else .status end')
  case "$state" in success) break ;; failure|cancelled|timed_out) exit 1 ;; esac
  sleep 15
done
gh run download 47093765019 --name signed-stable --dir new
grep -Fx 'Source: f26565918530a90d1452cc9572c53db69920a254' new/BUILD.txt
(cd new && sha256sum -c SHA256SUMS.txt)
