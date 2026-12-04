#!/usr/bin/env bash
# =============================================================================
#  Pin the images for the leads namespace install by digest, making sure each one exists in
#  ap-south-1 first, so the release pulls everything from one registry (ECR pull secret
#  leads-api-ecr). Runs on the BUILD agent (docker + buildx + aws); the Helm install runs on the
#  deploy agent, which needs no AWS access. Called by the Jenkinsfile stage
#  'Resolve images (leads namespace)'.
#
#  leads-api:  PROMOTE_DEVELOP=true (staging → QA): the develop image of this source tree,
#              re-tagged eoan/leads-api/leads-api:<LEADS_VERSION>-staging.<BUILD_NUMBER> (same
#              digest, nothing rebuilt), as a2c and grievance promote. Otherwise:
#              the image this build just pushed, $ECR_REPO:$IMMUTABLE_TAG in $AWS_REGION.
#              Already in ap-south-1 (staging, oan/leads-api): used as it is. Otherwise (the
#              legacy dev/main push to leads-a2c, us-west-2, left unchanged) it is copied to
#              ap-south-1 eoan/leads-api/leads-api:<LEADS_VERSION>-<branch>.<BUILD_NUMBER>
#              (dev -> 0.1.0-develop.<N>), the OAN naming standard.
#  telephony:  ap-south-1 eoan/leads-api/{lead-service,event-publisher,freeswitch}:<tag>, where
#              <tag> is TELEPHONY_TAG or, when empty, the build pinned in the chart. If missing:
#              copied from the old Telephony-Service push in ap-northeast-1
#              (freeswitch-<image>:<build>) when it is there; otherwise, for the chart pin only,
#              built from Telephony-Service TELEPHONY_SOURCE_REF (default develop) and pushed as
#              <version>-develop.src-<sha7>, which later builds of the same commit reuse.
#  Present in ap-south-1: used as it is (source not read). Copies use `docker buildx imagetools
#  create` (registry to registry, same digest, checked); a missing
#  ap-south-1 repository is created with the eoan settings (immutable, scan on push, AES256).
#
#  Env in (set by Jenkins / the Jenkinsfile):
#    AWS_ACCOUNT_ID, AWS_REGION, ECR_REPO, IMMUTABLE_TAG  the leads-api image this build pushed
#    BUILD_NUMBER, DEPLOY_TARGET                          name the ap-south-1 leads-api copy
#    LEADS_VERSION       optional, default 0.1.0 (the chart's appVersion)
#    TELEPHONY           true|false: install the telephony subchart
#    TELEPHONY_TAG       optional, e.g. 0.2.0-develop.2; empty = the build pinned in the chart
#    TELEPHONY_SOURCE_REF optional, default develop: the Telephony-Service branch built when
#                        the chart pin is missing from ECR
#    TEL_AWS_ACCESS_KEY_ID / TEL_AWS_SECRET_ACCESS_KEY
#                        optional (Jenkins TELEPHONY_AWS_CRED): an identity used only for the
#                        telephony images, needed only to copy one missing from ap-south-1 out
#                        of ap-northeast-1. Unset = the identity in use (ap-south-1 read).
#                        leads-api always uses the identity that pushed it
#  Out: the file named by $1, one Helm argument per line, for ci/deploy-leads-helm.sh.
# =============================================================================
set -euo pipefail
shopt -s inherit_errexit   # stop at the first failure inside $(...) too

out="${1:?usage: resolve-leads-images.sh <args-file>}"
: "${AWS_ACCOUNT_ID:?}" "${AWS_REGION:?}" "${ECR_REPO:?}" "${IMMUTABLE_TAG:?}"
TELEPHONY="${TELEPHONY:-true}"
TELEPHONY_TAG="${TELEPHONY_TAG:-}"
# Source of telephony images the chart pins but nobody has pushed yet (public repository).
TELEPHONY_SOURCE_REPO="${TELEPHONY_SOURCE_REPO:-https://github.com/Centre-for-Open-Societal-Systems/Telephony-Service.git}"
TELEPHONY_SOURCE_REF="${TELEPHONY_SOURCE_REF:-develop}"
LEADS_VERSION="${LEADS_VERSION:-0.1.0}"

DST_REGION=ap-south-1                      # every image of the release is pulled from here
DST_PREFIX=eoan/leads-api
TEL_SRC_REGION=ap-northeast-1              # where Telephony-Service pushes every build
TEL_SRC_PREFIX=freeswitch-                 # freeswitch-<image>:<BUILD_NUMBER>
CHART_TEL_VALUES=helm/leads-api/charts/telephony/values.yaml

registry() { echo "${AWS_ACCOUNT_ID}.dkr.ecr.$1.amazonaws.com"; }

digest_of() { # <region> <repository> <tag>  -> digest; empty if missing; fails on any other error
  local res err rc=0
  err=$(mktemp)
  # stderr kept apart: a CLI warning on a successful call must not hide the digest.
  res=$(aws ecr describe-images --region "$1" --repository-name "$2" --image-ids imageTag="$3" \
          --query 'imageDetails[0].imageDigest' --output text 2>"$err") || rc=$?
  if [ "$rc" -eq 0 ]; then
    rm -f "$err"
    [[ "$res" =~ ^sha256:[a-f0-9]{64}$ ]] && echo "$res"
    return 0
  fi
  if grep -qE 'ImageNotFoundException|RepositoryNotFoundException' "$err"; then rm -f "$err"; return 0; fi
  echo "aws ecr describe-images $2:$3 in $1 failed: $(cat "$err")" >&2
  rm -f "$err"
  return 1
}

# <dst repo> <dst tag> <src region> <src repo> <src tag>  -> digest of dst in ap-south-1.
# dst present: used as it is (the eoan repositories are immutable, so the tag cannot have
# moved) and the source is not read, so a pre-seeded image needs only ap-south-1 read access.
# dst missing: copied from src; fails if src is missing too or the copy's digest differs.
ensure_image() {
  local dst=$1 dtag=$2 sregion=$3 src=$4 stag=$5 d s
  d=$(digest_of "$DST_REGION" "$dst" "$dtag")
  if [ -n "$d" ]; then echo "$d"; return 0; fi
  s=$(digest_of "$sregion" "$src" "$stag")
  [ -n "$s" ] || { echo "missing everywhere: $dst:$dtag in $DST_REGION and $src:$stag in $sregion" >&2; return 1; }

  echo "copying $sregion $src:$stag -> $DST_REGION $dst:$dtag" >&2
  aws ecr describe-repositories --region "$DST_REGION" --repository-names "$dst" >/dev/null 2>&1 \
    || aws ecr create-repository --region "$DST_REGION" --repository-name "$dst" \
         --image-tag-mutability IMMUTABLE \
         --image-scanning-configuration scanOnPush=true \
         --encryption-configuration encryptionType=AES256 \
         --tags Key=owner,Value=leads-api Key=naming,Value=eoan-standard >/dev/null
  aws ecr get-login-password --region "$DST_REGION" \
    | docker login -u AWS --password-stdin "$(registry "$DST_REGION")" >/dev/null
  aws ecr get-login-password --region "$sregion" \
    | docker login -u AWS --password-stdin "$(registry "$sregion")" >/dev/null
  docker buildx imagetools create --tag "$(registry "$DST_REGION")/$dst:$dtag" \
    "$(registry "$sregion")/$src:$stag" >&2
  d=$(digest_of "$DST_REGION" "$dst" "$dtag")
  [ -n "$d" ] || { echo "copy of $dst:$dtag did not land in $DST_REGION" >&2; return 1; }
  [ "$d" = "$s" ] || { echo "copy of $dst:$dtag has digest $d, source has $s" >&2; return 1; }
  echo "$d"
}

# --- leads-api ---
# PROMOTE_DEVELOP=true (staging → QA, as a2c and grievance): the image develop built from this
# same source tree, tagged <LEADS_VERSION>-staging.<BUILD_NUMBER> in the same repository. Nothing
# is rebuilt: dev and staging run the same image (same digest). The develop build is found by its
# tag <ver>-develop.<N>-<sha7>, whose commit must have the tree of HEAD; the newest such build wins.
# None (develop has not built this tree yet): fails, so promote only after the develop build.
promote_develop() {
  local repo="$DST_PREFIX/leads-api" head_tree tag sha n best="" best_n=-1 stag digest manifest mtype
  head_tree=$(git rev-parse 'HEAD^{tree}')
  while read -r tag; do
    [[ "$tag" =~ ^${LEADS_VERSION//./\\.}-develop\.([0-9]+)-([0-9a-f]{7,})$ ]] || continue
    n=${BASH_REMATCH[1]}; sha=${BASH_REMATCH[2]}
    [ "$(git rev-parse -q --verify "${sha}^{tree}" 2>/dev/null || true)" = "$head_tree" ] || continue
    if [ "$n" -gt "$best_n" ]; then best_n=$n; best=$tag; fi
  done < <(aws ecr list-images --region "$DST_REGION" --repository-name "$repo" \
             --filter tagStatus=TAGGED --query 'imageIds[].imageTag' --output text | tr '\t' '\n')
  [ -n "$best" ] || { echo "no develop image of tree ${head_tree} in ${repo}: promote after the develop build of this commit has pushed" >&2; return 1; }

  stag="${LEADS_VERSION}-staging.${BUILD_NUMBER:?}"
  digest=$(digest_of "$DST_REGION" "$repo" "$best")
  if [ -z "$(digest_of "$DST_REGION" "$repo" "$stag")" ]; then
    # Same manifest under a second tag: registry side, no docker, same digest.
    manifest=$(aws ecr batch-get-image --region "$DST_REGION" --repository-name "$repo" \
                 --image-ids imageTag="$best" --query 'images[0].imageManifest' --output text)
    mtype=$(aws ecr batch-get-image --region "$DST_REGION" --repository-name "$repo" \
              --image-ids imageTag="$best" --query 'images[0].imageManifestMediaType' --output text)
    aws ecr put-image --region "$DST_REGION" --repository-name "$repo" --image-tag "$stag" \
      --image-manifest "$manifest" --image-manifest-media-type "$mtype" >/dev/null
  fi
  [ "$(digest_of "$DST_REGION" "$repo" "$stag")" = "$digest" ] \
    || { echo "promoted $repo:$stag does not have the digest of $best ($digest)" >&2; return 1; }
  echo "promoted ${repo}:${best} -> ${stag} (${digest})" >&2
  LEADS_REPO=$repo LEADS_TAG=$stag LEADS_DIGEST=$digest
}

if [ "${PROMOTE_DEVELOP:-false}" = "true" ]; then
  promote_develop
elif [ "$AWS_REGION" = "$DST_REGION" ]; then
  LEADS_REPO=$ECR_REPO
  LEADS_TAG=$IMMUTABLE_TAG
  LEADS_DIGEST=$(digest_of "$AWS_REGION" "$ECR_REPO" "$IMMUTABLE_TAG")
  [ -n "$LEADS_DIGEST" ] || { echo "no image ${ECR_REPO}:${IMMUTABLE_TAG} in ${AWS_REGION}" >&2; exit 1; }
else
  : "${BUILD_NUMBER:?}" "${DEPLOY_TARGET:?}"
  case "$DEPLOY_TARGET" in dev|develop) branch=develop ;; *) branch=$DEPLOY_TARGET ;; esac
  LEADS_REPO="$DST_PREFIX/leads-api"
  LEADS_TAG="${LEADS_VERSION}-${branch}.${BUILD_NUMBER}"
  LEADS_DIGEST=$(ensure_image "$LEADS_REPO" "$LEADS_TAG" "$AWS_REGION" "$ECR_REPO" "$IMMUTABLE_TAG")
fi
args=(
  --set-string "image.repository=$(registry "$DST_REGION")/${LEADS_REPO}"
  --set-string "image.tag=${LEADS_TAG}"
  --set-string "image.digest=${LEADS_DIGEST}"
)
echo "leads-api: ${LEADS_REPO}:${LEADS_TAG}@${LEADS_DIGEST}"

if [ "$TELEPHONY" != "true" ]; then
  args+=(--set telephony.enabled=false)
  printf '%s\n' "${args[@]}" > "$out"
  exit 0
fi

# --- telephony: read in ap-south-1 (Telephony-Service pushes there) with the identity in use;
#     TEL_AWS_* (Jenkins TELEPHONY_AWS_CRED), when given, is used instead, e.g. to copy a
#     missing image from ap-northeast-1 ---
if [ -n "${TEL_AWS_ACCESS_KEY_ID:-}" ] && [ -n "${TEL_AWS_SECRET_ACCESS_KEY:-}" ]; then
  export AWS_ACCESS_KEY_ID="$TEL_AWS_ACCESS_KEY_ID" AWS_SECRET_ACCESS_KEY="$TEL_AWS_SECRET_ACCESS_KEY"
  unset AWS_SESSION_TOKEN
  echo "telephony: using the TELEPHONY_AWS_CRED identity"
else
  echo "telephony: using this agent's identity (images expected in ${DST_REGION} ${DST_PREFIX}/*)"
fi

chart_tag() { # <image> -> the tag pinned in the chart
  awk -v img="$DST_PREFIX/$1" '
    $1=="repository:" && $2==img {f=1; next}
    f && $1=="tag:" {gsub(/"/,"",$2); print $2; exit}' "$CHART_TEL_VALUES"
}

TEL_IMAGES="lead-service event-publisher freeswitch"
TEL_KEYS="leadService eventPublisher freeswitch"

# All three telephony images, built from one Telephony-Service commit (public repository) and
# pushed to ap-south-1 as <version>-develop.src-<sha7>. The tag names the source commit, so a
# later build of the same commit reuses them, and it never clashes with the Telephony-Service
# job's own <version>-develop.<N>. Sets TEL_TAG.
build_from_source() { # <version, e.g. 0.2.0>
  local version=$1 work sha image repo context
  work=$(mktemp -d)
  # shellcheck disable=SC2064
  trap "rm -rf '$work'" RETURN
  git clone -q --depth 1 --branch "$TELEPHONY_SOURCE_REF" "$TELEPHONY_SOURCE_REPO" "$work/src"
  sha=$(git -C "$work/src" rev-parse --short=7 HEAD)
  TEL_TAG="${version}-develop.src-${sha}"
  local missing=""
  for image in $TEL_IMAGES; do
    [ -n "$(digest_of "$DST_REGION" "$DST_PREFIX/$image" "$TEL_TAG")" ] || missing="$missing $image"
  done
  if [ -z "$missing" ]; then
    echo "telephony: ${TEL_TAG} already built from ${TELEPHONY_SOURCE_REF}@${sha}" >&2
    return 0
  fi
  echo "telephony: building${missing} from ${TELEPHONY_SOURCE_REPO} ${TELEPHONY_SOURCE_REF}@${sha} as ${TEL_TAG}" >&2
  aws ecr get-login-password --region "$DST_REGION" \
    | docker login -u AWS --password-stdin "$(registry "$DST_REGION")" >/dev/null
  for image in $missing; do
    repo="$DST_PREFIX/$image"
    case "$image" in freeswitch) context="$work/src/freeswitch" ;; *) context="$work/src/service/$image" ;; esac
    aws ecr describe-repositories --region "$DST_REGION" --repository-names "$repo" >/dev/null 2>&1 \
      || aws ecr create-repository --region "$DST_REGION" --repository-name "$repo" \
           --image-tag-mutability IMMUTABLE \
           --image-scanning-configuration scanOnPush=true \
           --encryption-configuration encryptionType=AES256 \
           --tags Key=owner,Value=leads-api Key=naming,Value=eoan-standard >/dev/null
    docker buildx build --pull --platform linux/amd64 \
      --label "org.opencontainers.image.source=${TELEPHONY_SOURCE_REPO%.git}" \
      --label "org.opencontainers.image.revision=$(git -C "$work/src" rev-parse HEAD)" \
      --tag "$(registry "$DST_REGION")/$repo:$TEL_TAG" --push "$context" >&2
  done
}

args+=(--set telephony.enabled=true)
TEL_TAG="${TELEPHONY_TAG:-$(chart_tag freeswitch)}"
[ -n "$TEL_TAG" ] || { echo "no telephony tag in $CHART_TEL_VALUES" >&2; exit 1; }
for image in lead-service event-publisher; do
  [ "$(chart_tag "$image")" = "$(chart_tag freeswitch)" ] \
    || { echo "the chart pins different tags for the telephony images; pin one tag for all three" >&2; exit 1; }
done

present=true
for image in $TEL_IMAGES; do
  [ -n "$(digest_of "$DST_REGION" "$DST_PREFIX/$image" "$TEL_TAG")" ] || present=false
done
if [ "$present" != true ]; then
  build=${TEL_TAG##*.}                               # 0.1.0-develop.23 -> 23
  legacy=false
  if [[ "$build" =~ ^[0-9]+$ ]]; then
    legacy=true
    for image in $TEL_IMAGES; do
      [ -n "$(digest_of "$TEL_SRC_REGION" "${TEL_SRC_PREFIX}${image}" "$build")" ] || legacy=false
    done
  fi
  if [ "$legacy" = true ]; then
    :   # copied below by ensure_image (old Telephony-Service push in ap-northeast-1)
  elif [ -n "$TELEPHONY_TAG" ]; then
    echo "TELEPHONY_TAG=${TELEPHONY_TAG} is not in ${DST_REGION} ${DST_PREFIX}/{${TEL_IMAGES// /,}}" >&2
    exit 1
  else
    # The chart's pin is not built yet (e.g. the Telephony-Service job has not run): build the
    # images from TELEPHONY_SOURCE_REF instead of failing the deploy.
    echo "telephony: chart pin ${TEL_TAG} not in ${DST_REGION}; building from source" >&2
    build_from_source "${TEL_TAG%%-*}"
  fi
fi

set -- $TEL_KEYS
for image in $TEL_IMAGES; do
  key=$1; shift
  d=$(ensure_image "$DST_PREFIX/$image" "$TEL_TAG" "$TEL_SRC_REGION" "${TEL_SRC_PREFIX}${image}" "${TEL_TAG##*.}")
  # Always pass tag + the digest that exists in ap-south-1 (overrides the chart's pin).
  args+=(--set-string "telephony.${key}.image.tag=${TEL_TAG}"
         --set-string "telephony.${key}.image.digest=${d}")
  echo "telephony ${image}: ${TEL_TAG}@${d}"
done

printf '%s\n' "${args[@]}" > "$out"
