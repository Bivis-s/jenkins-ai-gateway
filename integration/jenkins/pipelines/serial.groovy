// demo/serial: one build at a time. While a build sleeps for SLEEP_SECONDS seconds, further builds wait
// in the queue ("Build #N is already in progress"). The job also has the property set directly by the
// provisioning script, because declarative options only take effect after the first run.
pipeline {
    agent any
    options {
        skipDefaultCheckout()
        disableConcurrentBuilds()
    }
    stages {
        stage('Work') {
            steps {
                sh '/usr/share/jgw/scripts/long-running.sh'
            }
        }
    }
}
