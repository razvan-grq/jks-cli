FROM jenkins/jenkins:lts

ENV JAVA_OPTS="-Djenkins.install.runSetupWizard=false -Dhudson.plugins.git.GitSCM.ALLOW_LOCAL_CHECKOUT=true"
ENV JENKINS_OPTS="--prefix=/jenkins"

RUN jenkins-plugin-cli --plugins \
    workflow-aggregator \
    workflow-multibranch \
    git \
    pipeline-stage-view \
    timestamper \
    junit \
    cloudbees-folder \
    matrix-auth

# Seed a local bare Git repository with tricky branch names (/, #, +) for on-demand multibranch testing (CR-06).
USER root
COPY sample-Jenkinsfile /tmp/sample-Jenkinsfile
RUN mkdir -p /usr/share/jenkins/sample-repos && \
    git init --bare /usr/share/jenkins/sample-repos/service-a.git && \
    TMP_REPO=$(mktemp -d) && \
    git clone /usr/share/jenkins/sample-repos/service-a.git "$TMP_REPO" && \
    cd "$TMP_REPO" && \
    git config user.email "ci@example.com" && \
    git config user.name "CI Bot" && \
    cp /tmp/sample-Jenkinsfile Jenkinsfile && \
    git checkout -b main && \
    git add Jenkinsfile && \
    git commit -m "Initial Jenkinsfile on main" && \
    git push origin main && \
    for b in "feature/x" "fix#12" "rel/1.0+b" "feature/add(x)" "team/@scope/pkg" "a=b,c" "feature/übung"; do \
        git checkout -b "$b" main && \
        echo "branch=$b" > branch.txt && \
        git add branch.txt && \
        git commit -m "Branch $b" && \
        git push origin "$b"; \
    done && \
    git --git-dir=/usr/share/jenkins/sample-repos/service-a.git symbolic-ref HEAD refs/heads/main && \
    rm -rf "$TMP_REPO" /tmp/sample-Jenkinsfile && \
    chown -R jenkins:jenkins /usr/share/jenkins/sample-repos

COPY --chown=root:root --chmod=0555 init.groovy.d/ /usr/share/jenkins/ref/init.groovy.d/

USER jenkins
