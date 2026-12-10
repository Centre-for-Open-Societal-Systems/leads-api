// =============================================================================
//  Jenkinsfile — leads-api (Spring Boot / verg).
//
//  This repo uses per-env STANDALONE "Pipeline from SCM" jobs (e.g. oan-leads-staging
//  checks out */staging and runs this file). Such jobs do NOT set env.BRANCH_NAME —
//  that only exists for multibranch jobs — so the target env is driven by the
//  DEPLOY_ENV build parameter the job supplies (default 'staging'). BRANCH_NAME is
//  honoured too, so the same file still works if ever run as a multibranch job.
//
//  Per env (DEPLOY_ENV):
//    staging -> build + push to ECR (oan/leads-api, ap-south-1) + ci/update-kustomize-ati.sh
//               (GitOps: bump the oan-kustomize `staging` overlay; ArgoCD on node 41 syncs)
//    other   -> build + push to the LEGACY ECR (leads-a2c, us-west-2) — previous behaviour,
//               no deploy step.
//  develop (formerly dev) branch -> leads namespace ONLY, whatever DEPLOY_ENV says: build + push to ap-south-1
//    eoan/leads-api/leads-api:0.1.0-develop.<build>, then Helm-install helm/leads-api (leads-api +
//    telephony unless TELEPHONY is unticked) into namespace `leads` (leads node 10.0.1.131). No
//    staging ECR push, no oan-kustomize/ArgoCD change, no legacy push.
//  staging branch -> as staging above, then the same Helm install (leads-api + leads-gateway, plus
//    telephony unless TELEPHONY is unticked) on the QA cluster qa.oanstaging.com, namespace leads
//    (QA node oan-qa-1, 10.0.1.82), with oan-qa-kubeconfig and
//    helm/environments/staging/*: the a2c staging layout. The ArgoCD/oan-kustomize bump is unchanged.
//  Other branches with DEPLOY_LEADS_NS=true: the env's push/GitOps above, then the same install;
//    a legacy us-west-2 image is copied to eoan/leads-api/leads-api (same digest). Digests on this
//    agent (ci/resolve-leads-images.sh), Helm on oan-ci-deploy (ci/deploy-leads-helm.sh), then the
//    public route as release leads-gateway (ci/deploy-leads-gateway.sh, chart apisix/k8s).
//
//  Tags:  <env>-<build>   immutable, pinned by oan-kustomize (staging uses a `staging-ati-`
//                         prefix -> staging-ati-<build>, uniform with the other repos)
//         <env>-latest    moving alias (convenience)
//
//  Agent needs: docker(+buildx), aws cli v2, git, curl (kustomize auto-fetched by the CI script).
//  Credentials: AWS_ACCOUNT_ID (string), aws-credentials (legacy path), oan-deployer
//               (GitHub App, contents:write on oan-kustomize). Staging ECR push uses the
//               agent's ambient AWS identity (must have ECR push on oan/*).
// =============================================================================
pipeline {
  agent any

  parameters {
    string(name: 'DEPLOY_ENV', defaultValue: 'staging',
           description: 'Target env: staging (oan ECR + GitOps) or dev/main (legacy ECR, no deploy)')
    // Helm install of helm/leads-api (leads-api + telephony) into namespace `leads`: always on
    // builds of the `dev` branch; other branches only with this ticked.
    // The existing push / GitOps stages run first and are never changed by it.
    booleanParam(name: 'DEPLOY_LEADS_NS', defaultValue: false,
           description: 'Install helm/leads-api (leads-api + telephony) into namespace leads. Always on for the dev branch; tick it to deploy from another branch')
    booleanParam(name: 'TELEPHONY', defaultValue: true,
           description: 'Install telephony in the same release, in namespace leads (never a separate namespace)')
    string(name: 'TELEPHONY_TAG', defaultValue: '',
           description: 'Telephony image tag in ap-south-1 eoan/leads-api/* (e.g. 0.2.0-develop.2); empty = the build pinned in the chart')
    // When the chart's pinned telephony images are not in ECR yet, Resolve builds them from this
    // Telephony-Service branch (public repository) and pushes <version>-develop.src-<sha7>.
    string(name: 'TELEPHONY_SOURCE_REF', defaultValue: 'develop',
           description: 'Telephony-Service branch built (and pushed as <version>-develop.src-<sha7>) when the telephony images pinned in the chart are not in ECR yet')
    // Telephony-Service pushes every build to ap-south-1 eoan/leads-api/* itself, so the images
    // are normally read there with this agent's AWS identity and no extra credential. Name an
    // AWS credential here only to copy an image that is still missing from ap-northeast-1.
    string(name: 'TELEPHONY_AWS_CRED', defaultValue: '',
           description: 'Optional Jenkins AWS credential (e.g. aws-credentials) for copying a telephony image missing from ap-south-1 out of ap-northeast-1; empty = this agent\'s identity, ap-south-1 only')
    string(name: 'LEADS_KUBECONFIG_CRED', defaultValue: 'oan-dev-kubeconfig',
           description: 'Jenkins secret-file credential: oan_dev deployer kubeconfig (jenkins-a2c-deployer, admin in leads via oan-helm environments/dev/values/oan-cluster-access.yaml)')
    // Staging only. The chart reads A2C_WEBHOOK_API_KEY from api6-gateway/oan-ivr-vendor at install
    // time, which needs `get` on that Secret (oan-helm environments/qa/values/oan-cluster-access.yaml
    // gatewayReadSecrets, applied by a cluster admin). A secret-text credential holding the key
    // replaces that lookup when it exists; missing = the chart's lookup, as before.
    string(name: 'A2C_WEBHOOK_KEY_CRED', defaultValue: 'leads-staging-a2c-webhook-key',
           description: 'Staging only: optional Jenkins secret-text credential holding the oan-ivr-vendor APISIX consumer key (A2C_WEBHOOK_API_KEY). Missing = the chart reads it from api6-gateway/oan-ivr-vendor')
    string(name: 'LEADS_VALUES_CRED', defaultValue: '',
           description: 'Optional Jenkins secret-file credential overriding helm/environments/dev/leads-api.yaml (e.g. real Elasticsearch host/credentials, telephony; template helm/leads-api/ci/deploy-values.example.yaml). Empty or missing = Git dev values; the DB password is read from frappe-common/oan-frappe-common-db')
  }

  options {
    timestamps()
    disableConcurrentBuilds()
    buildDiscarder(logRotator(numToKeepStr: '30'))
    timeout(time: 40, unit: 'MINUTES')
  }

  stages {
    stage('Resolve') {
      steps {
        script {
          // Effective env: the DEPLOY_ENV parameter (how these standalone jobs are wired),
          // falling back to BRANCH_NAME for a multibranch job, else 'dev'.
          // The dev branch goes to the leads namespace ONLY: never the staging ECR/GitOps, whatever
          // DEPLOY_ENV says (its default is 'staging', which a multibranch dev job would inherit).
          // The branch was renamed dev -> develop; accept both so the leads install keeps working.
          env.LEADS_ONLY = (['develop', 'dev'].contains(env.BRANCH_NAME)) ? 'true' : 'false'
          def envName = (env.LEADS_ONLY == 'true') ? 'dev'
                      : ((params.DEPLOY_ENV?.trim()) ?: (env.BRANCH_NAME?.trim()) ?: 'dev')
          env.DEPLOY_TARGET = envName
          env.IS_STAGING = (envName == 'staging') ? 'true' : 'false'
          // The staging branch also installs the chart on the QA cluster. Multibranch jobs set
          // BRANCH_NAME; the standalone "Pipeline from SCM" job only has GIT_BRANCH (origin/staging).
          def branch = (env.BRANCH_NAME?.trim()) ?: ((env.GIT_BRANCH ?: '').replaceFirst('^origin/', ''))
          env.STAGING_QA = (env.IS_STAGING == 'true' && branch == 'staging') ? 'true' : 'false'
          env.LEADS_ENV  = (env.STAGING_QA == 'true') ? 'staging' : 'dev'
          env.LEADS_KUBECONFIG = (env.STAGING_QA == 'true') ? 'oan-qa-kubeconfig' : params.LEADS_KUBECONFIG_CRED
          // Telephony on dev and staging alike (TELEPHONY, default on). On QA, namespace leads is
          // privileged for FreeSWITCH's hostNetwork (oan-helm QA namespace-guard) and staging has its
          // own SIP trunk (helm/environments/staging/leads-api.yaml).
          env.TELEPHONY_ON = params.TELEPHONY ? 'true' : 'false'
          // leads namespace install: automatic for the develop branch (pushes and merges included;
          // pull-request builds are PR-<n>, never develop), on request for any other branch.
          env.DEPLOY_LEADS = (env.LEADS_ONLY == 'true' || env.STAGING_QA == 'true' || params.DEPLOY_LEADS_NS) ? 'true' : 'false'
          // oan-helm channel the chart is published to after a successful deploy (stage 'Publish chart'):
          // develop -> repository/develop/, staging -> repository/staging/ (Rancher repo oan-staging).
          env.CHART_CHANNEL = (env.LEADS_ONLY == 'true') ? 'develop' : ((env.STAGING_QA == 'true') ? 'staging' : '')

          if (env.LEADS_ONLY == 'true') {
            // dev -> straight to the leads install's registry, ap-south-1 eoan/leads-api/leads-api
            // (immutable repo: one tag, no moving alias), the OAN naming standard.
            env.AWS_REGION    = 'ap-south-1'
            env.ECR_REPO      = 'eoan/leads-api/leads-api'
            // The short commit keeps the tag unique when the job's build numbers restart (the dev ->
            // develop rename made a new job from #1 while 0.1.0-develop.3..15 already exist).
            def sha = env.GIT_COMMIT ?: ''
            sha = (sha.length() >= 7) ? sha.substring(0, 7) : sha
            env.IMMUTABLE_TAG = sha ? "0.1.0-develop.${env.BUILD_NUMBER}-${sha}" : "0.1.0-develop.${env.BUILD_NUMBER}"
            env.MOVING_TAG    = ''
          } else {
            // staging -> the cluster's ECR (ap-south-1, oan/*). Everything else keeps the
            // legacy target so existing main builds are unchanged.
            if (env.IS_STAGING == 'true') {
              env.AWS_REGION = 'ap-south-1'
              env.ECR_REPO   = 'oan/leads-api'
            } else {
              env.AWS_REGION = 'us-west-2'
              env.ECR_REPO   = 'leads-a2c'
            }
            // staging (the ATI/GitOps path) publishes under a `staging-ati-` prefix so the
            // immutable tag reads staging-ati-<build>, uniform with the other repos. Non-staging
            // (legacy main) keeps its <env>- tag.
            def tagPrefix     = (envName == 'staging') ? 'staging-ati' : envName
            env.IMMUTABLE_TAG = "${tagPrefix}-${env.BUILD_NUMBER}"
            env.MOVING_TAG    = "${tagPrefix}-latest"
          }
          echo "env=${envName} leads-only=${env.LEADS_ONLY} staging=${env.IS_STAGING} region=${env.AWS_REGION} repo=${env.ECR_REPO} tag=${env.IMMUTABLE_TAG} leads-ns=${env.DEPLOY_LEADS} leads-env=${env.LEADS_ENV} telephony=${env.TELEPHONY_ON}"
        }
      }
    }

    // staging -> the cluster's ECR (oan/leads-api, ap-south-1). buildx --push exports the
    // image straight to ECR (no local load) so there is NOTHING in `docker images` to
    // `docker rmi` afterwards. Auth = the agent's ambient AWS identity, same as
    // oan_a2c/registries. (If the buildkit CACHE grows on the shared agent, prune it with a
    // scoped `docker buildx prune -f` — never `docker system prune`, which wipes other jobs.)
    stage('Build & Push (staging → oan ECR)') {
      when { expression { env.IS_STAGING == 'true' } }
      steps {
        withCredentials([string(credentialsId: 'AWS_ACCOUNT_ID', variable: 'AWS_ACCOUNT_ID')]) {
          sh '''#!/usr/bin/env bash
            set -euo pipefail
            REGISTRY="${AWS_ACCOUNT_ID}.dkr.ecr.${AWS_REGION}.amazonaws.com"
            IMAGE_URI="${REGISTRY}/${ECR_REPO}"

            aws ecr get-login-password --region "${AWS_REGION}" \
              | docker login --username AWS --password-stdin "${REGISTRY}"

            DOCKER_BUILDKIT=1 docker buildx build \
              --tag "${IMAGE_URI}:${IMMUTABLE_TAG}" \
              --tag "${IMAGE_URI}:${MOVING_TAG}" \
              --file Dockerfile \
              --push .
            echo "Pushed ${IMAGE_URI}:${IMMUTABLE_TAG} (+ ${MOVING_TAG})"
          '''
        }
      }
    }

    // dev / main -> UNCHANGED legacy behaviour: `docker build` + push to the legacy ECR
    // (leads-a2c, us-west-2) using the existing `aws-credentials`. `docker build` loads the
    // image into the local store, so it IS removed afterwards (docker rmi). AWS_ACCOUNT_ID
    // only builds the registry URL (same account as staging); the push auth comes from the
    // aws-credentials binding.
    // dev branch -> ap-south-1 eoan/leads-api/leads-api only (agent identity, as for staging).
    // The repository is created with the eoan settings if missing, as resolve-leads-images.sh does.
    stage('Build & Push (dev → eoan ECR, leads only)') {
      when { expression { env.LEADS_ONLY == 'true' } }
      steps {
        withCredentials([string(credentialsId: 'AWS_ACCOUNT_ID', variable: 'AWS_ACCOUNT_ID')]) {
          sh '''#!/usr/bin/env bash
            set -euo pipefail
            REGISTRY="${AWS_ACCOUNT_ID}.dkr.ecr.${AWS_REGION}.amazonaws.com"
            IMAGE_URI="${REGISTRY}/${ECR_REPO}"

            aws ecr describe-repositories --region "${AWS_REGION}" --repository-names "${ECR_REPO}" >/dev/null 2>&1 \
              || aws ecr create-repository --region "${AWS_REGION}" --repository-name "${ECR_REPO}" \
                   --image-tag-mutability IMMUTABLE \
                   --image-scanning-configuration scanOnPush=true \
                   --encryption-configuration encryptionType=AES256 \
                   --tags Key=owner,Value=leads-api Key=naming,Value=eoan-standard >/dev/null

            aws ecr get-login-password --region "${AWS_REGION}" \
              | docker login --username AWS --password-stdin "${REGISTRY}"

            DOCKER_BUILDKIT=1 docker buildx build \
              --tag "${IMAGE_URI}:${IMMUTABLE_TAG}" \
              --file Dockerfile \
              --push .
            echo "Pushed ${IMAGE_URI}:${IMMUTABLE_TAG}"
          '''
        }
      }
    }

    stage('Build & Push (legacy → leads-a2c)') {
      when { expression { env.IS_STAGING != 'true' && env.LEADS_ONLY != 'true' } }
      steps {
        withCredentials([
          string(credentialsId: 'AWS_ACCOUNT_ID', variable: 'AWS_ACCOUNT_ID'),
          [$class: 'AmazonWebServicesCredentialsBinding', credentialsId: 'aws-credentials']
        ]) {
          sh '''#!/usr/bin/env bash
            set -euo pipefail
            REGISTRY="${AWS_ACCOUNT_ID}.dkr.ecr.${AWS_REGION}.amazonaws.com"
            IMAGE_URI="${REGISTRY}/${ECR_REPO}"

            aws ecr get-login-password --region "${AWS_REGION}" \
              | docker login --username AWS --password-stdin "${REGISTRY}"

            docker build -t "${IMAGE_URI}:${IMMUTABLE_TAG}" -t "${IMAGE_URI}:${MOVING_TAG}" -f Dockerfile .
            docker push "${IMAGE_URI}:${IMMUTABLE_TAG}"
            docker push "${IMAGE_URI}:${MOVING_TAG}"
            # docker build loaded these into the local store -> scoped cleanup only.
            docker rmi "${IMAGE_URI}:${IMMUTABLE_TAG}" "${IMAGE_URI}:${MOVING_TAG}" || true
            echo "Pushed ${IMAGE_URI}:${IMMUTABLE_TAG} (+ ${MOVING_TAG})"
          '''
        }
      }
    }

    // staging -> GitOps: bump the oan-kustomize `staging` overlay to the new image.
    // Auth is the `oan-deployer` GitHub App (contents:write on oan-kustomize only);
    // gitUsernamePassword mints a short-lived installation token. All kustomize logic
    // lives in ci/update-kustomize-ati.sh.
    stage('staging → GitOps (ArgoCD@41)') {
      when { expression { env.IS_STAGING == 'true' } }
      steps {
        withCredentials([
          string(credentialsId: 'AWS_ACCOUNT_ID', variable: 'AWS_ACCOUNT_ID'),
          gitUsernamePassword(credentialsId: 'oan-deployer', gitToolName: 'Default')
        ]) {
          sh '''#!/usr/bin/env bash
            set -euo pipefail
            chmod +x ci/update-kustomize-ati.sh
            # args: <overlay> <kustomize image match-name> <new image ref>
            ci/update-kustomize-ati.sh staging leads-api \
              "${AWS_ACCOUNT_ID}.dkr.ecr.${AWS_REGION}.amazonaws.com/${ECR_REPO}:${IMMUTABLE_TAG}"
          '''
        }
      }
    }

    // dev branch builds, or DEPLOY_LEADS_NS: install the image this build pushed, plus telephony, with
    // the helm/leads-api chart into namespace `leads`. Runs after the existing push/GitOps
    // stages and never changes them. A failure marks the build UNSTABLE, not green.
    // Two steps, as in the registries (oan-helm docs/release/environments.md §4):
    //   1. on this build agent (AWS identity): pin every image by digest;
    //   2. on the oan-ci-deploy agent (reaches the clusters): helm upgrade with the
    //      oan-dev-kubeconfig (admin in leads). Secrets come from LEADS_VALUES_CRED, never Git.
    stage('Resolve images (leads namespace)') {
      when { expression { env.DEPLOY_LEADS == 'true' } }
      steps {
        catchError(buildResult: 'UNSTABLE', stageResult: 'FAILURE') {
          script {
            def creds = [string(credentialsId: 'AWS_ACCOUNT_ID', variable: 'AWS_ACCOUNT_ID')]
            // leads-api is read (and, from the legacy us-west-2 push, copied to ap-south-1
            // eoan/leads-api/leads-api, same digest) with the identity that pushed it: the legacy
            // push authenticates with aws-credentials; staging uses the agent's identity.
            if (env.IS_STAGING != 'true' && env.LEADS_ONLY != 'true') {
              creds <<[$class: 'AmazonWebServicesCredentialsBinding', credentialsId: 'aws-credentials']
            }
            // Telephony images are read in ap-south-1 eoan/leads-api/* (pushed there by
            // Telephony-Service) with the identity in use above. Only when TELEPHONY_AWS_CRED names
            // a credential is it bound, under its own names, to copy a missing image from
            // ap-northeast-1. A missing chart pin with no ap-northeast-1 source is built from
            // Telephony-Service TELEPHONY_SOURCE_REF (public) and pushed to ap-south-1.
            def telCred = params.TELEPHONY_AWS_CRED?.trim()
            if (env.TELEPHONY_ON == 'true' && telCred) {
              creds << [$class: 'AmazonWebServicesCredentialsBinding', credentialsId: telCred,
                        accessKeyVariable: 'TEL_AWS_ACCESS_KEY_ID', secretKeyVariable: 'TEL_AWS_SECRET_ACCESS_KEY']
            }
            withCredentials(creds) {
              // staging → QA runs the image develop built (promoted, not rebuilt), as a2c does.
              withEnv(["PROMOTE_DEVELOP=${env.STAGING_QA}",
                       "TELEPHONY=${env.TELEPHONY_ON}",
                       "TELEPHONY_TAG=${params.TELEPHONY_TAG?.trim() ?: ''}",
                       "TELEPHONY_SOURCE_REF=${params.TELEPHONY_SOURCE_REF?.trim() ?: 'develop'}"]) {
                sh '''#!/usr/bin/env bash
                  set -euo pipefail
                  bash ci/resolve-leads-images.sh leads-images.args
                '''
              }
            }
            stash name: 'leads-images', includes: 'leads-images.args'
            env.LEADS_IMAGES_RESOLVED = 'true'
          }
        }
      }
    }

    stage('Deploy (Helm → leads namespace)') {
      when {
        beforeAgent true   // decide first; do not take the deploy agent for a skipped stage
        expression { env.DEPLOY_LEADS == 'true' && env.LEADS_IMAGES_RESOLVED == 'true' }
      }
      agent { label 'oan-ci-deploy' }
      steps {
        catchError(buildResult: 'UNSTABLE', stageResult: 'FAILURE') {
          unstash 'leads-images'
          script {
            def creds = [file(credentialsId: env.LEADS_KUBECONFIG, variable: 'KUBECONFIG')]
            // Optional overrides file. The dev values in Git plus the database's own Secret
            // (read by the chart at install time) are enough on their own, so a missing
            // credential is skipped, not an error.
            // The overrides file is a dev one: never layered over the staging values.
            def valuesCred = (env.LEADS_ENV == 'dev') ? params.LEADS_VALUES_CRED?.trim() : ''
            if (valuesCred) {
              try {
                withCredentials([file(credentialsId: valuesCred, variable: 'PROBE')]) { }
                creds << file(credentialsId: valuesCred, variable: 'LEADS_VALUES_FILE')
                echo "values: Git dev values + credential ${valuesCred}"
              } catch (err) {
                echo "values: credential ${valuesCred} not found; using the Git dev values and the database Secret only"
              }
            }
            // The A2C webhook key on staging: from a Jenkins credential when one exists, so the
            // deploy does not need `get` on api6-gateway/oan-ivr-vendor (see A2C_WEBHOOK_KEY_CRED).
            def keyCred = (env.LEADS_ENV == 'staging') ? params.A2C_WEBHOOK_KEY_CRED?.trim() : ''
            if (keyCred) {
              try {
                withCredentials([string(credentialsId: keyCred, variable: 'PROBE')]) { }
                creds << string(credentialsId: keyCred, variable: 'A2C_WEBHOOK_API_KEY')
                echo "A2C webhook key: credential ${keyCred}"
              } catch (err) {
                echo "A2C webhook key: credential ${keyCred} not found; the chart reads api6-gateway/oan-ivr-vendor"
              }
            }
            withCredentials(creds) {
              sh '''#!/usr/bin/env bash
                set -euo pipefail
                bash ci/deploy-leads-helm.sh leads-images.args
              '''
            }
            env.LEADS_DEPLOYED = 'true'   // only a chart that installed is published
          }
        }
        // The public route (POST /leads/v1/initiate only) as release leads-gateway, like a2c-gateway.
        // Its own catchError: a gateway failure marks the build UNSTABLE but never undoes the app deploy.
        catchError(buildResult: 'UNSTABLE', stageResult: 'FAILURE') {
          withCredentials([file(credentialsId: env.LEADS_KUBECONFIG, variable: 'KUBECONFIG')]) {
            sh '''#!/usr/bin/env bash
              set -euo pipefail
              bash ci/deploy-leads-gateway.sh
            '''
          }
        }
      }
    }

    // Like oan_a2c_service and sandbox-platform: the chart that just installed, with its digest-pinned images,
    // goes to oan-helm repository/develop/ (develop) or repository/staging/ (staging), the Helm repositories
    // Rancher lists. staging publishes only a source tree develop published first. Runs on the build agent
    // (python3, docker, git) and only after a successful Helm deploy; a failure marks the build UNSTABLE.
    // ci/publish-chart.sh has the steps.
    stage('Publish chart') {
      when { expression { env.CHART_CHANNEL && env.LEADS_DEPLOYED == 'true' } }
      steps {
        catchError(buildResult: 'UNSTABLE', stageResult: 'UNSTABLE') {
          unstash 'leads-images'
          script {
            if (env.CHART_CHANNEL == 'staging') {
              // The workspace holds the staging branch only; the develop commits the chart index names are needed.
              withCredentials([gitUsernamePassword(credentialsId: scm.userRemoteConfigs[0].credentialsId, gitToolName: 'Default')]) {
                sh 'git fetch --quiet --no-tags origin +refs/heads/develop:refs/remotes/origin/develop'
              }
            }
          }
          withCredentials([usernamePassword(credentialsId: 'oan-helm-fork-token', usernameVariable: 'GH_USER', passwordVariable: 'GH_TOKEN')]) {
            sh 'bash ci/publish-chart.sh leads-images.args'
          }
        }
      }
    }
  }

  post {
    // Bound the BuildKit cache so the shared agent's disk can't fill over many builds.
    // The staging path uses `buildx --push` (nothing lands in `docker images` to rmi), but
    // the build CACHE still accumulates in the separate BuildKit store. --max-used-space
    // caps it at ~20GB (buildx v0.34+). Scoped to the build cache only.
    always  { sh 'docker buildx prune -f --max-used-space=20GB 2>/dev/null || true' }
    success { echo "OK  ${env.DEPLOY_TARGET} #${env.BUILD_NUMBER} -> ${env.IMMUTABLE_TAG}" }
    failure { echo "FAIL ${env.DEPLOY_TARGET} #${env.BUILD_NUMBER}" }
  }
}
