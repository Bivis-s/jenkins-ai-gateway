// Provisions the disposable test Jenkins for Jenkins AI Gateway integration tests.
// Runs once per JENKINS_HOME: guarded by $JENKINS_HOME/.jgw-provisioned.
// After provisioning, a background thread runs the seed builds one after another and then
// writes $JENKINS_HOME/.jgw-seeded (build-snapshot.sh waits for that file).
import com.cloudbees.hudson.plugins.folder.Folder
import com.cloudbees.plugins.credentials.CredentialsParameterDefinition
import com.cloudbees.plugins.credentials.CredentialsScope
import com.cloudbees.plugins.credentials.SystemCredentialsProvider
import com.cloudbees.plugins.credentials.domains.Domain
import hudson.init.InitMilestone
import hudson.model.*
import hudson.security.GlobalMatrixAuthorizationStrategy
import hudson.security.HudsonPrivateSecurityRealm
import hudson.tasks.ArtifactArchiver
import hudson.tasks.Shell
import hudson.util.Secret
import jenkins.branch.BranchSource
import jenkins.model.Jenkins
import jenkins.model.ParameterizedJobMixIn
import jenkins.plugins.git.GitSCMSource
import jenkins.plugins.git.traits.BranchDiscoveryTrait
import jenkins.security.ApiTokenProperty
import org.jenkinsci.plugins.matrixauth.AuthorizationType
import org.jenkinsci.plugins.matrixauth.PermissionEntry
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition
import org.jenkinsci.plugins.workflow.job.WorkflowJob
import org.jenkinsci.plugins.workflow.job.properties.DisableConcurrentBuildsJobProperty
import org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject

import java.util.logging.Logger

def log = Logger.getLogger('jgw-provision')
def j = Jenkins.get()
def home = j.rootDir
def provisioned = new File(home, '.jgw-provisioned')
if (provisioned.exists()) {
    log.info('jgw: already provisioned, skipping')
    return
}

final String GATEWAY_TOKEN = '11aabbccddeeff00112233445566778899'
final String READONLY_TOKEN = '1100112233445566778899aabbccddeeff'
final String JGW = '/usr/share/jgw'

// ---------------------------------------------------------------- system
j.setNumExecutors(4)
j.setSlaveAgentPort(-1)
j.setNoUsageStatistics(true)
j.setSystemMessage('Disposable test Jenkins for Jenkins AI Gateway integration tests. Not for real use.')

// ---------------------------------------------------------------- security
def realm = new HudsonPrivateSecurityRealm(false, false, null)
realm.createAccount('admin', 'admin-test-password')
def gw = realm.createAccount('gateway-test', 'gateway-test-password')
def ro = realm.createAccount('readonly', 'readonly-test-password')
j.setSecurityRealm(realm)

def strategy = new GlobalMatrixAuthorizationStrategy()
['admin', 'gateway-test'].each { u ->
    strategy.add(Jenkins.ADMINISTER, new PermissionEntry(AuthorizationType.USER, u))
}
[Jenkins.READ, Item.READ, Item.DISCOVER, View.READ].each { p ->
    strategy.add(p, new PermissionEntry(AuthorizationType.USER, 'readonly'))
}
j.setAuthorizationStrategy(strategy)

def addToken = { User u, String name, String value ->
    def prop = u.getProperty(ApiTokenProperty)
    if (prop == null) {
        prop = new ApiTokenProperty()
        u.addProperty(prop)
    }
    // ApiTokenProperty.addFixedNewToken(String, String): no expiration date.
    prop.addFixedNewToken(name, value)
    u.setFullName(u.id)
    u.save()
}
addToken(gw, 'gateway-integration', GATEWAY_TOKEN)
addToken(ro, 'readonly-integration', READONLY_TOKEN)

// ---------------------------------------------------------------- credentials
SystemCredentialsProvider.getInstance().getStore().addCredentials(Domain.global(),
        new StringCredentialsImpl(CredentialsScope.GLOBAL, 'demo-secret-text', 'Demo secret text (test only)',
                Secret.fromString('demo-secret-value-not-real')))

// ---------------------------------------------------------------- jobs
def shell = { String script -> new Shell(new File("${JGW}/scripts/${script}").text) }
def pipelineScript = { String name -> new File("${JGW}/pipelines/${name}").text }

def demo = j.createProject(Folder, 'demo')
demo.setDescription('Demo jobs for gateway integration tests')

// demo/freestyle-params
def fp = demo.createProject(FreeStyleProject, 'freestyle-params')
fp.setDescription('Freestyle job with supported parameter types; archives out/result.txt and out/nested/data.bin')
fp.addProperty(new ParametersDefinitionProperty([
        new StringParameterDefinition('GREETING', 'hello', 'Greeting word printed by the build'),
        new TextParameterDefinition('NOTES', 'line one\nline two', 'Multi-line free text'),
        new BooleanParameterDefinition('FLAG', false, 'A boolean flag'),
        new ChoiceParameterDefinition('TARGET', ['dev', 'staging', 'prod'] as String[], 'Deployment target'),
        new PasswordParameterDefinition('SECRET_PW', 'default-secret-pw', 'Password parameter (never printed)'),
]))
fp.buildersList.add(shell('freestyle-params.sh'))
def archiver = new ArtifactArchiver('out/**')
archiver.setFingerprint(false)
fp.publishersList.add(archiver)
fp.save()

// demo/freestyle-batch: like freestyle-params but without the password parameter, which batches refuse
def fb = demo.createProject(FreeStyleProject, 'freestyle-batch')
fb.setDescription('Freestyle job for batch launches (no password parameter); archives out/result.txt and out/nested/data.bin')
fb.addProperty(new ParametersDefinitionProperty([
        new StringParameterDefinition('GREETING', 'hello', 'Greeting word printed by the build'),
        new TextParameterDefinition('NOTES', 'line one\nline two', 'Multi-line free text'),
        new BooleanParameterDefinition('FLAG', false, 'A boolean flag'),
        new ChoiceParameterDefinition('TARGET', ['dev', 'staging', 'prod'] as String[], 'Deployment target'),
]))
fb.buildersList.add(shell('freestyle-params.sh'))
def fbArchiver = new ArtifactArchiver('out/**')
fbArchiver.setFingerprint(false)
fb.publishersList.add(fbArchiver)
fb.save()

// demo/unsupported-params
def up = demo.createProject(FreeStyleProject, 'unsupported-params')
up.setDescription('Has a credentials parameter and a file parameter, which the gateway must reject')
up.addProperty(new ParametersDefinitionProperty([
        new StringParameterDefinition('NAME', 'world', 'An ordinary string parameter'),
        new CredentialsParameterDefinition('DEPLOY_CREDENTIALS', 'Credentials parameter',
                'demo-secret-text', 'org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl', true),
        new FileParameterDefinition('UPLOAD', 'File parameter'),
]))
up.buildersList.add(new Shell('#!/bin/sh\necho "NAME=${NAME}"\n'))
up.save()

// demo/pipeline-stages
def ps = demo.createProject(WorkflowJob, 'pipeline-stages')
ps.setDescription('Declarative pipeline with stages Build/Test/Package, JUnit report, ANSI colours, a 6000+ char line')
ps.addProperty(new ParametersDefinitionProperty([
        new BooleanParameterDefinition('FAIL', false, 'Fail the Test stage with a failing JUnit test'),
        new StringParameterDefinition('SLEEP_SECONDS', '0', 'Seconds to sleep in the Build stage'),
]))
ps.setDefinition(new CpsFlowDefinition(pipelineScript('pipeline-stages.groovy'), true))
ps.save()

// demo/long-running
def lr = demo.createProject(WorkflowJob, 'long-running')
lr.setDescription('Prints one line per second for SLEEP_SECONDS seconds; for follow/stop tests')
lr.addProperty(new ParametersDefinitionProperty([
        new StringParameterDefinition('SLEEP_SECONDS', '120', 'How long to run, in seconds'),
]))
lr.setDefinition(new CpsFlowDefinition(pipelineScript('long-running.groovy'), true))
lr.save()

// demo/big-log
def bl = demo.createProject(FreeStyleProject, 'big-log')
bl.setDescription('Prints about SIZE_MB MiB of log; lines are exactly 100 bytes')
bl.addProperty(new ParametersDefinitionProperty([
        new StringParameterDefinition('SIZE_MB', '5', 'Approximate log size in MiB'),
]))
bl.buildersList.add(shell('big-log.sh'))
bl.save()

// demo/disabled-job
def dj = demo.createProject(FreeStyleProject, 'disabled-job')
dj.setDescription('Disabled job: not buildable')
dj.buildersList.add(new Shell('#!/bin/sh\necho "should never run"\n'))
dj.makeDisabled(true)
dj.save()

// demo/serial: no concurrent builds, so a second build waits in the queue (batch stop tests)
def sj = demo.createProject(WorkflowJob, 'serial')
sj.setDescription('One build at a time; further builds wait in the queue while one sleeps SLEEP_SECONDS seconds')
sj.addProperty(new ParametersDefinitionProperty([
        new StringParameterDefinition('SLEEP_SECONDS', '60', 'How long to run, in seconds'),
]))
sj.addProperty(new DisableConcurrentBuildsJobProperty())
sj.setDefinition(new CpsFlowDefinition(pipelineScript('serial.groovy'), true))
sj.save()

// demo/drift-params: the batch rerun tests change these definitions and restore them afterwards
def dp = demo.createProject(FreeStyleProject, 'drift-params')
dp.setDescription('Parameter definitions that the rerun tests change in place; prints the values it received')
dp.addProperty(new ParametersDefinitionProperty([
        new StringParameterDefinition('GREETING', 'hello', 'Greeting word'),
        new ChoiceParameterDefinition('TARGET', ['dev', 'staging', 'prod'] as String[], 'Deployment target'),
        new StringParameterDefinition('OLD', 'old-default', 'A parameter that the tests remove'),
        new BooleanParameterDefinition('FLAG', false, 'A boolean flag'),
]))
dp.buildersList.add(shell('drift-params.sh'))
dp.save()

// secret/forbidden-job
def secret = j.createProject(Folder, 'secret')
secret.setDescription('Outside the gateway allowlist')
def fj = secret.createProject(FreeStyleProject, 'forbidden-job')
fj.setDescription('Trivial job that the gateway must not expose')
fj.buildersList.add(new Shell('#!/bin/sh\necho "forbidden job ran"\n'))
fj.save()

// platform/payments: multibranch pipeline over the local repo /srv/git/payments.git.
// Branches: main -> job "main"; feature/login -> job "feature%2Flogin".
def platform = j.createProject(Folder, 'platform')
def payments = platform.createProject(WorkflowMultiBranchProject, 'payments')
def source = new GitSCMSource('file:///srv/git/payments.git')
source.setTraits([new BranchDiscoveryTrait()])
payments.getSourcesList().add(new BranchSource(source))
payments.save()

j.save()
provisioned.text = new Date().toString() + '\n'
log.info('jgw: provisioning done')

// ---------------------------------------------------------------- seed builds
Thread.start('jgw-seed') {
    def seeded = new File(home, '.jgw-seeded')
    // A new thread has no security context; run as SYSTEM so items are visible.
    def acl = hudson.security.ACL.as2(hudson.security.ACL.SYSTEM2)
    try {
        while (Jenkins.get().initLevel != InitMilestone.COMPLETED) {
            sleep(500)
        }
        sleep(2000)
        def runJob = { String fullName, Map overrides ->
            def job = Jenkins.get().getItemByFullName(fullName, Job)
            def values = []
            def pdp = job.getProperty(ParametersDefinitionProperty)
            pdp?.parameterDefinitions?.each { d ->
                if (overrides.containsKey(d.name)) {
                    def v = overrides[d.name]
                    values << (d instanceof BooleanParameterDefinition
                            ? new BooleanParameterValue(d.name, v as boolean)
                            : new StringParameterValue(d.name, v as String))
                } else {
                    values << d.getDefaultParameterValue()
                }
            }
            def actions = values ? [new ParametersAction(values), new CauseAction(new Cause.UserIdCause('admin'))]
                    : [new CauseAction(new Cause.UserIdCause('admin'))]
            // Static helper returns the Queue.Item; its future completes when the build finishes.
            def item = ParameterizedJobMixIn.scheduleBuild2(job, 0, actions as Action[])
            def run = item.getFuture().get()
            log.info("jgw seed: ${fullName} #${run.number} -> ${run.result}")
            return run
        }
        runJob('demo/pipeline-stages', [FAIL: false])
        runJob('demo/pipeline-stages', [FAIL: true])
        runJob('demo/freestyle-params', [GREETING: 'seeded', TARGET: 'staging', FLAG: true])
        runJob('demo/long-running', [SLEEP_SECONDS: '3'])
        // stage history of long-running for the "slower than usual" mark: five short completed builds
        5.times { runJob('demo/long-running', [SLEEP_SECONDS: '1']) }
        runJob('demo/serial', [SLEEP_SECONDS: '1'])
        runJob('demo/big-log', [SIZE_MB: '1'])
        runJob('secret/forbidden-job', [:])

        // Branch indexing of platform/payments builds every discovered branch once.
        def mb = Jenkins.get().getItemByFullName('platform/payments', WorkflowMultiBranchProject)
        mb.scheduleBuild2(0)
        def deadline = System.currentTimeMillis() + 300_000
        while (System.currentTimeMillis() < deadline) {
            def jobs = ['platform/payments/main', 'platform/payments/feature%2Flogin'].collect {
                Jenkins.get().getItemByFullName(it, WorkflowJob)
            }
            if (jobs.every { it != null && it.lastBuild != null && !it.lastBuild.building }) {
                break
            }
            sleep(1000)
        }
        // Let queue and disk writes settle.
        while (!Jenkins.get().queue.isEmpty() || Jenkins.get().computers.any { it.countBusy() > 0 }) {
            sleep(500)
        }
        seeded.text = new Date().toString() + '\n'
        log.info('jgw seed: done')
    } catch (Throwable t) {
        log.severe("jgw seed failed: ${t}")
        new File(home, '.jgw-seed-failed').text = t.toString() + '\n'
    } finally {
        acl.close()
    }
}
