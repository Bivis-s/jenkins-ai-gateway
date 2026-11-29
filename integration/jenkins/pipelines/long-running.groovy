// demo/long-running: prints a line every second for SLEEP_SECONDS seconds (default 120).
pipeline {
    agent any
    options { skipDefaultCheckout() }
    stages {
        stage('Wait') {
            steps {
                sh '/usr/share/jgw/scripts/long-running.sh'
            }
        }
    }
}
