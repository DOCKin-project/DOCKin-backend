// CI/CD (PRODUCTION-READINESS R1·R2·R5, docs/OPERATIONS-DEPLOY.md). Jenkins 구성은 jenkins/.
//
// PR·브랜치: 빠른 검사 -> 테스트 -> 빌드 -> 스모크
// main:      위에 더해 이미지 푸시 -> 사람 승인 -> 배포
// 롤백:      main에서 DEPLOY_TAG에 커밋 해시를 넣고 빌드 — 앞 단계를 건너뛰고 그 이미지를 배포한다
pipeline {
  agent any

  options {
    // 배포는 겹치면 안 되고 도중에 취소해서도 안 된다.
    disableConcurrentBuilds()
    timeout(time: 60, unit: 'MINUTES')
    timestamps()
    buildDiscarder(logRotator(numToKeepStr: '30'))
  }

  parameters {
    string(name: 'DEPLOY_TAG', defaultValue: '', description: '(main) 빌드 없이 이 태그를 배포 — 롤백')
  }

  stages {
    stage('빠른 검사') {
      when { expression { !params.DEPLOY_TAG } }
      steps { sh 'bash scripts/ci/fast-checks.sh' }
    }

    stage('테스트') {
      when { expression { !params.DEPLOY_TAG } }
      steps { sh './gradlew test --no-daemon' }
      post {
        always {
          junit testResults: 'build/test-results/test/*.xml', allowEmptyResults: true
          archiveArtifacts artifacts: 'build/reports/tests/test/**', allowEmptyArchive: true
        }
      }
    }

    stage('빌드') {
      when { expression { !params.DEPLOY_TAG } }
      steps {
        sh './gradlew bootJar --no-daemon'
        // build.gradle의 buildInfo와 같은 명령 — /actuator/info의 커밋과 태그가 같아야 한다.
        script { env.TAG = sh(script: 'git rev-parse --short HEAD', returnStdout: true).trim() }
        sh 'docker build -t dockin-app:$TAG .'
      }
    }

    stage('스모크 테스트') {
      when { expression { !params.DEPLOY_TAG } }
      steps { sh 'bash scripts/ci/smoke-test.sh dockin-app:$TAG' }
    }

    stage('이미지 푸시') {
      when { allOf { branch 'main'; expression { !params.DEPLOY_TAG } } }
      steps {
        withCredentials([usernamePassword(credentialsId: 'dockerhub', usernameVariable: 'DOCKER_USER', passwordVariable: 'DOCKER_PASS')]) {
          sh '''
            [ -n "$DOCKER_USER" ] || { echo "DOCKER_USERNAME이 비어 있다"; exit 1; }
            export DOCKER_CONFIG=$(mktemp -d)
            trap 'rm -rf "$DOCKER_CONFIG"' EXIT
            printf '%s' "$DOCKER_PASS" | docker login -u "$DOCKER_USER" --password-stdin
            for t in "$TAG" latest; do
              docker tag "dockin-app:$TAG" "$DOCKER_USER/dockin-app:$t"
              docker push "$DOCKER_USER/dockin-app:$t"
            done
          '''
        }
      }
    }

    stage('배포') {
      when { branch 'main' }
      steps {
        script {
          withCredentials([string(credentialsId: 'ec2-host', variable: 'EC2_HOST')]) {
            env.HAS_TARGET = env.EC2_HOST ? 'yes' : ''
          }
          if (!env.HAS_TARGET) {
            echo '배포 대상(EC2_HOST)이 없어 건너뛴다'
            return
          }
          timeout(time: 30, unit: 'MINUTES') {
            input message: "${params.DEPLOY_TAG ?: env.TAG} 를 운영에 배포할까요?", ok: '배포'
          }
          withCredentials([
            usernamePassword(credentialsId: 'dockerhub', usernameVariable: 'DOCKER_USER', passwordVariable: 'DOCKER_PASS'),
            string(credentialsId: 'ec2-host', variable: 'EC2_HOST'),
            string(credentialsId: 'ec2-username', variable: 'EC2_USERNAME'),
            string(credentialsId: 'ec2-host-key', variable: 'EC2_HOST_KEY'),
            string(credentialsId: 'ec2-ssh-key-b64', variable: 'EC2_SSH_KEY_B64')
          ]) {
            sh 'bash scripts/ci/remote-deploy.sh "${DEPLOY_TAG:-$TAG}"'
          }
        }
      }
    }
  }

  post {
    success { script { notifyMain('success') } }
    failure { script { notifyMain('failure') } }
  }
}

def notifyMain(String result) {
  if (env.BRANCH_NAME != 'main') return
  withCredentials([usernamePassword(credentialsId: 'github', usernameVariable: 'GH_USER', passwordVariable: 'GITHUB_TOKEN')]) {
    sh "bash scripts/ci/notify-issue.sh ${result} \"\$BUILD_URL\""
  }
}
