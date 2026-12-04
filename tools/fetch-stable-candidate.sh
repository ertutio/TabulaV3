set -euo pipefail
[[ "$CANDIDATE_RUN" =~ ^[0-9]+$ && "$CANDIDATE_SHA" =~ ^[0-9a-f]{40}$ ]]
for attempt in {1..60}; do
  state=$(gh run view "$CANDIDATE_RUN" --json status,conclusion --jq 'if .status == "completed" then .conclusion else .status end')
  case "$state" in success) break ;; failure|cancelled|timed_out) exit 1 ;; esac
  sleep 15
done
gh api "repos/ertutio/TabulaV3/actions/runs/$CANDIDATE_RUN" | jq -e --arg sha "$CANDIDATE_SHA" '.head_sha == $sha and .head_branch == "master" and .conclusion == "success" and .path == ".github/workflows/publish-release.yml"'
gh run download "$CANDIDATE_RUN" --name signed-stable --dir new
grep -Fx "Source: $CANDIDATE_SHA" new/BUILD.txt
(cd new && sha256sum -c SHA256SUMS.txt)
