set -euo pipefail
for attempt in {1..60}; do
  state=$(gh run view 47069279481 --json status,conclusion --jq 'if .status == "completed" then .conclusion else .status end')
  case "$state" in success) break ;; failure|cancelled|timed_out) exit 1 ;; esac
  sleep 15
done
gh run download 47069279481 --name signed-stable --dir new
grep -Fx 'Source: 97e4464758c0ae93e3a700ac60f769e1a4c55a1d' new/BUILD.txt
(cd new && sha256sum -c SHA256SUMS.txt)
