#!/bin/bash
set -euo pipefail

GITHUB_BRANCH="${1}"

if [[ $(git status) == *"nothing to commit"* ]]; then
    echo "Nothing to commit. All code formatted correctly."
else
    echo "Formatted some code. Going to push the changes."
    git config --global user.name 'Sentry Github Bot'
    git config --global user.email 'bot+github-bot@sentry.io'
    git fetch
    git checkout ${GITHUB_BRANCH}
    git commit -am "Format code"
    git push --set-upstream origin ${GITHUB_BRANCH}
    # Fail so unformatted code never shows a green check. Pushes made with GITHUB_TOKEN don't start
    # workflows, so the formatting commit is only checked once the author pushes again.
    echo "::error::Unformatted code. Pushed a formatting commit; pull it and push again to re-run CI."
    exit 1
fi
