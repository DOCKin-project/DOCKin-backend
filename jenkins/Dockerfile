# DOCKin CI/CD용 Jenkins. 띄우는 법은 docs/OPERATIONS-DEPLOY.md 2절.
FROM docker:29-cli AS docker-cli

FROM jenkins/jenkins:lts-jdk21
USER root
RUN apt-get update && apt-get install -y --no-install-recommends jq openssh-client && rm -rf /var/lib/apt/lists/*
# 빌드·Testcontainers·스모크 테스트는 호스트 도커 데몬에서 돈다(소켓 마운트). 여기에는 클라이언트만 넣는다.
COPY --from=docker-cli /usr/local/bin/docker /usr/local/bin/docker
COPY --from=docker-cli /usr/local/libexec/docker/cli-plugins /usr/local/libexec/docker/cli-plugins
USER jenkins
COPY plugins.txt /usr/share/jenkins/ref/plugins.txt
RUN jenkins-plugin-cli --plugin-file /usr/share/jenkins/ref/plugins.txt
