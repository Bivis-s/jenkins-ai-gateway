# Disposable test Jenkins for Jenkins AI Gateway integration tests ("base" image).
# A container from this image provisions itself on first start (users, token, jobs) and runs
# the seed builds in the background; build-snapshot.sh turns the result into
# jgw-test-jenkins:snapshot, which starts in seconds.
FROM jenkins/jenkins:2.580.2-lts-jdk21

# JENKINS_HOME lives at a NON-volume path: the base image declares VOLUME /var/jenkins_home,
# whose content would be neither committed nor baked into a derived image.
ENV JENKINS_HOME=/opt/jgw-home \
    HOME=/opt/jgw-home \
    COPY_REFERENCE_FILE_LOG=/opt/jgw-home/copy_reference_file.log \
    JAVA_OPTS="-Djenkins.install.runSetupWizard=false -Djenkins.model.Jenkins.slaveAgentPort=-1 -Dhudson.plugins.git.GitSCM.ALLOW_LOCAL_CHECKOUT=true -Xms256m -Xmx768m -XX:+UseSerialGC"

# Plugins first so that editing scripts does not invalidate the plugin layer.
COPY plugins.txt /usr/share/jenkins/ref/plugins.txt
RUN sed 's/\r$//' /usr/share/jenkins/ref/plugins.txt > /tmp/plugins.txt \
 && jenkins-plugin-cli --plugin-file /tmp/plugins.txt \
 && rm /tmp/plugins.txt

USER root
COPY init.groovy.d/ /usr/share/jenkins/ref/init.groovy.d/
COPY scripts/ /usr/share/jgw/scripts/
COPY pipelines/ /usr/share/jgw/pipelines/

# Normalise line endings (files may be checked out on Windows), build the local git
# repository used by the multibranch project platform/payments.
RUN set -eux; \
    find /usr/share/jgw /usr/share/jenkins/ref/init.groovy.d -type f -exec sed -i 's/\r$//' {} +; \
    chmod 0755 /usr/share/jgw/scripts/*.sh; \
    mkdir -p /opt/jgw-home /srv/git; \
    tmp="$(mktemp -d)"; cd "$tmp"; \
    git init -q -b main; \
    git config user.email ci@example.test; git config user.name "Test CI"; \
    cp /usr/share/jgw/pipelines/payments-Jenkinsfile Jenkinsfile; \
    echo "payments service" > README.md; \
    git add -A; git commit -qm "Initial commit"; \
    git checkout -qb feature/login; \
    echo "login feature" > LOGIN.md; git add -A; git commit -qm "Add login feature"; \
    git clone -q --bare "$tmp" /srv/git/payments.git; \
    cd /; rm -rf "$tmp"; \
    chown -R jenkins:jenkins /opt/jgw-home /srv/git

USER jenkins

EXPOSE 8080
