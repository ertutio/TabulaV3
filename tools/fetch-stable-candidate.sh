set -euo pipefail
for attempt in {1..60}; do
  state=$(gh run view 47084480459 --json status,conclusion --jq 'if .status == "completed" then .conclusion else .status end')
  case "$state" in success) break ;; failure|cancelled|timed_out) exit 1 ;; esac
  sleep 15
done
gh run download 47084480459 --name signed-stable --dir new
grep -Fx 'Source: 771cb5ab9789740c67ed7e91c931fee69e460682' new/BUILD.txt
(cd new && sha256sum -c SHA256SUMS.txt)
