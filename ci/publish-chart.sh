#!/usr/bin/env bash
# Jenkins stage "Publish chart" (develop and staging, after a successful leads namespace deploy): publishes
# helm/leads-api (chart leads-api) and apisix/k8s (chart oan-leads-gateway) to oan-helm repository/<channel>/,
# the Helm repositories Rancher lists (oan-staging), the way oan_a2c_service (with oan-a2c-gateway),
# oan_grievance_service, oan_da_app_services and sandbox-platform publish theirs. For each chart in turn:
#
#   1. version   <N.N.N of Chart.yaml>-<channel>.<BUILD_NUMBER> (ci/package_chart.py version)
#   2. staging   the develop chart built from this same source tree must be in repository/develop/: staging only
#                publishes what develop published first (oan.org/promoted-from names it)
#   3. package   the chart (leads-api: with the images the deploy used, digest-pinned, leads-images.args from
#                ci/resolve-leads-images.sh), then helm package
#   4. publish   ci/package_chart.py publish (oan-helm scripts/ci/publish_chart.py; GH_TOKEN = oan-helm-fork-token)
#
# Needs: CHART_CHANNEL (develop|staging), BUILD_NUMBER, GH_TOKEN, and the args file as $1. On staging the
# workspace must also have origin/develop fetched (the Jenkinsfile does it). DRY_RUN=1 publishes nothing.
set -euo pipefail

export LEADS_IMAGES="${1:?usage: publish-chart.sh <leads-images.args>}"
SOURCE_COMMIT=$(git rev-parse --verify HEAD)
COMMIT_SUBJECT=$(git log -1 --pretty=%s)
export SOURCE_COMMIT COMMIT_SUBJECT

publish_one() {
  export PUBLISH_CHART="$1"
  local version
  version=$(python3 ci/package_chart.py version)
  export PROMOTED_FROM=
  echo "Chart $PUBLISH_CHART $version from $SOURCE_COMMIT"

  if [ "$CHART_CHANNEL" = staging ]; then
    # The develop commits the index names are in this clone once origin/develop is fetched.
    local tree charts candidate commit
    tree=$(git rev-parse "HEAD^{tree}")
    charts=$(python3 ci/package_chart.py develop-charts)
    while read -r candidate commit; do
      [ -n "$commit" ] || continue
      if [ "$(git rev-parse --verify --quiet "$commit^{tree}" || true)" = "$tree" ]; then
        PROMOTED_FROM=$candidate
        break
      fi
    done <<< "$charts"
    if [ -z "$PROMOTED_FROM" ]; then
      echo "No $PUBLISH_CHART chart in oan-helm repository/develop/ was built from this source tree: let the" >&2
      echo "develop build of this commit publish its chart, then build staging again. Nothing is published." >&2
      return 1
    fi
    echo "Promoted from develop chart $PROMOTED_FROM"
  fi

  python3 ci/package_chart.py stage
  docker run --rm -u "$(id -u):$(id -g)" -e HOME=/tmp -v "$PWD/built-chart:/out" alpine/helm:3.16.3 \
    package "/out/src/$PUBLISH_CHART" --version "$version" --destination /out
  rm -rf built-chart/src
  python3 ci/package_chart.py publish
}

# In order, under set -e: a failure stops the script (the stage goes UNSTABLE in Jenkins). Not `publish_one x ||`,
# which would switch errexit off inside the function.
publish_one leads-api
publish_one oan-leads-gateway
