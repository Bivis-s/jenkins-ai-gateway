// demo/pipeline-stages: inline sandboxed declarative pipeline (no SCM).
// Parameters (FAIL, SLEEP_SECONDS) are defined on the job by the provisioning script.
pipeline {
    agent any
    options { skipDefaultCheckout() }
    stages {
        stage('Build') {
            steps {
                echo "Pipeline parameters: FAIL=${params.FAIL} SLEEP_SECONDS=${params.SLEEP_SECONDS}"
                sh '/usr/share/jgw/scripts/stages-build.sh'
            }
        }
        stage('Test') {
            steps {
                sh '/usr/share/jgw/scripts/stages-test.sh'
            }
            post {
                always {
                    junit testResults: 'reports/*.xml'
                }
            }
        }
        stage('Package') {
            steps {
                sh '/usr/share/jgw/scripts/stages-package.sh'
                archiveArtifacts artifacts: 'dist/app.tar.gz,build/app.txt', fingerprint: false
            }
        }
    }
    post {
        always {
            archiveArtifacts artifacts: 'reports/*.xml', allowEmptyArchive: true, fingerprint: false
        }
    }
}
