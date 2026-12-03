set -euo pipefail
for attempt in {1..60}; do
  state=$(gh run view 47069855026 --json status,conclusion --jq 'if .status == "completed" then .conclusion else .status end')
  case "$state" in success) break ;; failure|cancelled|timed_out) exit 1 ;; esac
  sleep 15
done
gh run download 47069855026 --name signed-stable --dir new
grep -Fx 'Source: 35304ae24e4ffda580502b192f15fbb7e993460b' new/BUILD.txt
(cd new && sha256sum -c SHA256SUMS.txt)
