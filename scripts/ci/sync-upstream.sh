#!/usr/bin/env bash
# Merges the Reikai commit behind the newest official nightly into the checked-out fork branch and
# pushes it. That exact commit, not the newest upstream branch: branches are committed to in any
# order, and an experimental one would stay in the fork for good.
#
# One open issue tells the owner when a sync is stuck; the next sync that goes through closes it.
# Writes merged=true to $GITHUB_OUTPUT when there is something new to build.
#
# Environment: PREVIEW_REPO (official nightly bucket), UPSTREAM_URL, FORK_REPO, BRANCH, GH_TOKEN.
set -euo pipefail

: "${PREVIEW_REPO:?}" "${UPSTREAM_URL:?}" "${FORK_REPO:?}" "${BRANCH:?}"
GITHUB_OUTPUT="${GITHUB_OUTPUT:-/dev/null}"
ISSUE_TITLE="Upstream sync is stuck"

# shellcheck source=scripts/ci/lib.sh
. "$(dirname "$0")/lib.sh"

open_issue() {
  gh issue list --repo "$FORK_REPO" --state open --limit 100 --json number,title \
    | jq -r --arg title "$ISSUE_TITLE" '[.[] | select(.title == $title)][0].number // empty'
}

# The title stays the same, so a problem that lasts a week is one issue with a current body.
stuck() {
  local issue
  echo "::error::$1"
  issue=$(open_issue)
  if [ -n "$issue" ]; then
    gh issue edit "$issue" --repo "$FORK_REPO" --body "$2"
  else
    gh issue create --repo "$FORK_REPO" --title "$ISSUE_TITLE" --body "$2"
  fi
  exit 1
}

unstuck() {
  local issue
  issue=$(open_issue)
  [ -z "$issue" ] || gh issue close "$issue" --repo "$FORK_REPO" --comment "$1"
}

tag=$(latest_nightly_tag)
sha=$(nightly_source_commit "$tag")
if ! [[ "$sha" =~ ^[0-9a-f]{40}$ ]]; then
  echo "::error::Cannot read the commit of the newest official nightly ('$tag') from $PREVIEW_REPO"
  exit 1
fi
echo "Newest official nightly: $tag ($sha)"

git fetch --no-tags "$UPSTREAM_URL" "$sha"

if git merge-base --is-ancestor "$sha" HEAD; then
  echo "Already contains $tag."
  unstuck "The fork already contains $tag."
  exit 0
fi

# [skip ci]: a push made with a deploy key would start the nightly build a second time, next to the
# one the workflow calls itself.
if ! git merge --no-edit -m "chore(sync): merge upstream nightly $tag [skip ci]" "$sha"; then
  conflicts=$(git diff --name-only --diff-filter=U | sed 's/^/- `/; s/$/`/')
  git merge --abort
  stuck "Merging $tag conflicts" "$(cat <<EOF
Merging the official nightly \`$tag\` (\`$sha\`) into \`$BRANCH\` conflicts in:

$conflicts

Resolve it locally:

\`\`\`
git switch $BRANCH && git pull
git fetch $UPSTREAM_URL $sha
git merge $sha
\`\`\`
EOF
)"
fi

if ! git push origin "HEAD:$BRANCH"; then
  workflows=$(git diff --name-only "HEAD^1" HEAD -- .github/workflows | sed 's/^/- `/; s/$/`/')
  stuck "Pushing the merge of $tag was refused" "$(cat <<EOF
The official nightly \`$tag\` merges cleanly into \`$BRANCH\`, but GitHub refused the push.

${workflows:+Upstream changed these workflow files, which the built-in Actions token may not push. Set the \`SYNC_DEPLOY_KEY\` secret (a deploy key with write access), or merge and push it yourself:

$workflows
}
The run's log has the exact reason.
EOF
)"
fi

echo "merged=true" >> "$GITHUB_OUTPUT"
echo "Merged $tag and pushed it to $BRANCH."
unstuck "Merged $tag."
