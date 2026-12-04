set -euo pipefail
for attempt in {1..60}; do
  state=$(gh run view 47255748586 --json status,conclusion --jq 'if .status == "completed" then .conclusion else .status end')
  case "$state" in success) break ;; failure|cancelled|timed_out) exit 1 ;; esac
  sleep 15
done
gh run download 47255748586 --name signed-stable --dir new
grep -Fx 'Source: 10e1c09a3ecc7026faf97c5c57666d59975c7c79' new/BUILD.txt
(cd new && sha256sum -c SHA256SUMS.txt)
