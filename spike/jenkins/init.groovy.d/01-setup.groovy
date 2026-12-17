import jenkins.model.*
import hudson.security.*
import jenkins.security.ApiTokenProperty
import com.cloudbees.hudson.plugins.folder.Folder
import org.jenkinsci.plugins.workflow.job.WorkflowJob
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition
import org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject
import jenkins.branch.BranchSource
import jenkins.plugins.git.GitSCMSource
import jenkins.plugins.git.traits.BranchDiscoveryTrait

def instance = Jenkins.get()

// Configure local user `jdoe` with API token written to /tmp/jdoe.token
def realm = new HudsonPrivateSecurityRealm(false)
def user = realm.createAccount("jdoe", "spike-pass-not-used")
instance.setSecurityRealm(realm)

def strategy = new FullControlOnceLoggedInAuthorizationStrategy()
strategy.setAllowAnonymousRead(false)
instance.setAuthorizationStrategy(strategy)

def prop = user.getProperty(ApiTokenProperty.class)
def tokenResult = prop.tokenStore.generateNewToken("jks-spike")
user.save()
new File("/tmp/jdoe.token").text = tokenResult.plainValue

// Create Folder: Platform
def folder = instance.createProject(Folder.class, "Platform")

// Downstream job: Platform/Service-A-E2E
def downstream = folder.createProject(WorkflowJob.class, "Service-A-E2E")
downstream.setDefinition(new CpsFlowDefinition('''
pipeline {
    agent any
    options { timestamps() }
    parameters {
        string(name: 'SUITE', defaultValue: 'ALL', description: 'Suite filter')
    }
    stages {
        stage('Run E2E') {
            steps {
                echo "Running E2E suite=${params.SUITE}"
                writeFile file: 'junit.xml', text: '<testsuite name="e2e" tests="2" failures="0" skipped="1"><testcase classname="E2E" name="testPass"/><testcase classname="E2E" name="testSkip"><skipped/></testcase></testsuite>'
                junit 'junit.xml'
                writeFile file: 'result.txt', text: 'downstream-artifact-ok'
                archiveArtifacts artifacts: 'result.txt'
            }
        }
    }
}
''', true))
downstream.save()

// Parent job: Platform/CI-Service-A (with all param types + downstream trigger + artifact + junit)
def parent = folder.createProject(WorkflowJob.class, "CI-Service-A")
parent.setDefinition(new CpsFlowDefinition('''
pipeline {
    agent any
    options { timestamps() }
    parameters {
        string(name: 'TEST_FILTER', defaultValue: 'ALL', description: 'Filter tests')
        booleanParam(name: 'RUN_E2E', defaultValue: true, description: 'Run downstream E2E')
        choice(name: 'TARGET_ENV', choices: ['NONE', 'STAGING', 'PROD'], description: 'Deploy target')
        text(name: 'NOTES', defaultValue: 'line1\\nline2', description: 'Multiline notes')
        password(name: 'DEPLOY_SECRET', defaultValue: 'super-secret-default', description: 'Secret param')
    }
    stages {
        stage('Build') {
            steps {
                echo "Building filter=${params.TEST_FILTER} env=${params.TARGET_ENV}"
                sleep time: 1, unit: 'SECONDS'
                writeFile file: 'build-report.txt', text: 'parent-artifact-content'
                archiveArtifacts artifacts: 'build-report.txt'
                writeFile file: 'unit.xml', text: '<testsuite name="unit" tests="2" failures="0"><testcase classname="Unit" name="testA"/><testcase classname="Unit" name="testB"/></testsuite>'
                junit 'unit.xml'
            }
        }
        stage('Trigger E2E') {
            when { expression { params.RUN_E2E == true } }
            steps {
                build job: '/Platform/Service-A-E2E', parameters: [string(name: 'SUITE', value: params.TEST_FILTER)], wait: true
            }
        }
    }
}
''', true))
parent.save()

// Unbuilt job with parameters ONLY inside Jenkinsfile (never run yet -> checks empty parameterDefinitions!)
def unbuilt = folder.createProject(WorkflowJob.class, "Unbuilt-Branch")
unbuilt.setDefinition(new CpsFlowDefinition('''
pipeline {
    agent any
    parameters {
        string(name: 'LATE_PARAM', defaultValue: 'abc')
    }
    stages {
        stage('Init') { steps { echo "init" } }
    }
}
''', true))
unbuilt.save()

// Job for testing GET /build and matrix-param ';' rejection
def remoteJob = folder.createProject(WorkflowJob.class, "Remote-Trigger-Test")
remoteJob.setDefinition(new CpsFlowDefinition('''
pipeline {
    agent any
    stages { stage('Ping') { steps { echo "triggered" } } }
}
''', true))
remoteJob.save()

// Multibranch Pipeline job: Platform/Service-A-MB (local bare Git repo with main, feature/x, fix#12, rel/1.0+b)
def mb = folder.createProject(WorkflowMultiBranchProject.class, "Service-A-MB")
def gitSource = new GitSCMSource("/usr/share/jenkins/sample-repos/service-a.git")
gitSource.setTraits([new BranchDiscoveryTrait()])
mb.getSourcesList().add(new BranchSource(gitSource))
mb.save()
mb.scheduleBuild2(0)

instance.save()
println("JKS SPIKE INIT COMPLETE")
