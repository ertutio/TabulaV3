set -euo pipefail
for attempt in {1..60}; do
  state=$(gh run view 47058806133 --json status,conclusion --jq 'if .status == "completed" then .conclusion else .status end')
  case "$state" in success) break ;; failure|cancelled|timed_out) exit 1 ;; esac
  sleep 15
done
gh run download 47058806133 --name signed-stable --dir new
grep -Fx 'Source: 3f2162372c0a792131c922f548ac96672e2d883c' new/BUILD.txt
(cd new && sha256sum -c SHA256SUMS.txt)
