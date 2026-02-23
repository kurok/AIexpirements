@Library('namecheap/devops') _

properties([
    buildDiscarder(logRotator(numToKeepStr: '10')),
    pipelineTriggers([cron('0 8 * * 5')])
])

// ---------------------------------------------------------------------------
// Shared state — defined before the pipeline block so all stages can access it
// ---------------------------------------------------------------------------
def versionResults = [:]
def updatesFound   = []
def hasErrors      = false

pipeline {
    agent any

    environment {
        FLOCK_CREDENTIALS_ID = 'flock_notification_token_devops_group'
        JENKINS_URL          = 'https://jenkins.devops.namecheap.net'
        OCTOPUS_URL          = 'https://octopus.corp.namecheap.net'
        VAULT_URL            = 'https://vault.devops.namecheap.net'
        VERSION_HISTORY_FILE = 'version_history.json'
        OCTOPUS_API_KEY_ID   = 'octopusAPIKey'
    }

    stages {

        // ------------------------------------------------------------------ //
        // Stage 1: fetch current and latest versions for all services in      //
        // parallel so the stage completes in the time of the slowest check.   //
        // ------------------------------------------------------------------ //
        stage('Check Versions') {
            steps {
                script {
                    echo "Starting version checks at ${new Date().format('MMM dd, yyyy HH:mm z')}"

                    parallel(
                        Jenkins: {
                            try {
                                versionResults.jenkins = checkJenkinsVersion(
                                    serverUrl: env.JENKINS_URL,
                                    silent: false
                                )
                            } catch (Exception e) {
                                echo "Failed to check Jenkins version: ${e.message}"
                                hasErrors = true
                                versionResults.jenkins = makeErrorResult('Jenkins', e.message)
                            }
                        },
                        'Octopus Deploy': {
                            try {
                                versionResults.octopus = checkOctopusVersion(
                                    serverUrl: env.OCTOPUS_URL,
                                    apiKeyCredentialsId: env.OCTOPUS_API_KEY_ID,
                                    silent: false
                                )
                            } catch (Exception e) {
                                echo "Failed to check Octopus version: ${e.message}"
                                hasErrors = true
                                versionResults.octopus = makeErrorResult('Octopus Deploy', e.message)
                            }
                        },
                        'HashiCorp Vault': {
                            try {
                                versionResults.vault = checkVaultVersion(
                                    serverUrl: env.VAULT_URL,
                                    silent: false
                                )
                            } catch (Exception e) {
                                echo "Failed to check Vault version: ${e.message}"
                                hasErrors = true
                                versionResults.vault = makeErrorResult('HashiCorp Vault', e.message)
                            }
                        }
                    )
                }
            }
        }

        // ------------------------------------------------------------------ //
        // Stage 2: compare results against history; track which updates are   //
        // genuinely new (not yet notified) so we don't spam the channel.      //
        // ------------------------------------------------------------------ //
        stage('Update Version History') {
            steps {
                script {
                    def versionHistory = [:]

                    if (fileExists(env.VERSION_HISTORY_FILE)) {
                        def historyContent = readFile(env.VERSION_HISTORY_FILE)
                        versionHistory = new groovy.json.JsonSlurperClassic().parseText(historyContent)
                    }

                    versionResults.each { service, result ->
                        if (!result.error && result.updateAvailable) {
                            def historyKey = "${service}_${result.latestVersion}"
                            if (!versionHistory.containsKey(historyKey)) {
                                updatesFound << result
                                versionHistory[historyKey] = [
                                    notifiedAt    : new Date().format('yyyy-MM-dd HH:mm:ss z'),
                                    currentVersion: result.currentVersion,
                                    latestVersion : result.latestVersion
                                ]
                                echo "${result.productName}: queued notification for ${result.latestVersion}"
                            } else {
                                echo "${result.productName}: ${result.latestVersion} already notified — skipping"
                            }
                        }
                    }

                    writeFile(
                        file: env.VERSION_HISTORY_FILE,
                        text: groovy.json.JsonOutput.prettyPrint(
                            groovy.json.JsonOutput.toJson(versionHistory)
                        )
                    )
                    archiveArtifacts artifacts: env.VERSION_HISTORY_FILE, allowEmptyArchive: true
                }
            }
        }

        // ------------------------------------------------------------------ //
        // Stage 3: send a Flock message only when there are new updates.      //
        // The `when` guard keeps this stage out of the UI when not needed.    //
        // ------------------------------------------------------------------ //
        stage('Send Notifications') {
            when {
                expression { return updatesFound.size() > 0 }
            }
            steps {
                script {
                    def productEmojis = [
                        'Jenkins'        : '🔧',
                        'Octopus Deploy' : '🐙',
                        'HashiCorp Vault': '🔐'
                    ]

                    def lines = ["🔔 *New Software Updates Available* 🔔\n"]
                    updatesFound.each { update ->
                        def emoji = productEmojis.getOrDefault(update.productName, '📦')
                        lines << "${emoji} *${update.productName}*"
                        lines << "   Current: `${update.currentVersion}`"
                        lines << "   Latest:  `${update.latestVersion}` ✨\n"
                    }
                    lines << "━━━━━━━━━━━━━━━━━━━━━━━━"
                    lines << "📅 _${new Date().format('MMM dd, yyyy HH:mm z')}_"
                    lines << "🔗 ${env.BUILD_URL}"

                    try {
                        flock(env.FLOCK_CREDENTIALS_ID, [text: lines.join('\n')])
                        echo "Notification sent successfully to Flock DevOps room"
                    } catch (Exception e) {
                        echo "Failed to send Flock notification: ${e.message}"
                        currentBuild.result = 'UNSTABLE'
                    }
                }
            }
        }

        // ------------------------------------------------------------------ //
        // Stage 4: produce a human-readable summary, archive it, and set the  //
        // build description/status for quick inspection in the Jenkins UI.    //
        // ------------------------------------------------------------------ //
        stage('Generate Report') {
            steps {
                script {
                    def reportLines = [
                        '=== VERSION CHECK SUMMARY ===',
                        "Date: ${new Date().format('MMM dd, yyyy HH:mm z')}",
                        ''
                    ]

                    versionResults.each { service, result ->
                        reportLines << "${result.productName}:"
                        if (result.error) {
                            reportLines << "  Status: ERROR - ${result.error}"
                        } else {
                            reportLines << "  Current: ${result.currentVersion}"
                            reportLines << "  Latest:  ${result.latestVersion}"
                            reportLines << "  Update Available: ${result.updateAvailable ? 'YES' : 'NO'}"
                        }
                        reportLines << ''
                    }

                    reportLines << "New Updates Found: ${updatesFound.size()}"
                    reportLines << "Has Errors: ${hasErrors ? 'YES' : 'NO'}"
                    reportLines << '=============================='

                    def summaryText = reportLines.join('\n')
                    echo summaryText
                    writeFile(file: 'version_check_summary.txt', text: summaryText)
                    archiveArtifacts artifacts: 'version_check_summary.txt', allowEmptyArchive: true

                    if (hasErrors) {
                        currentBuild.result      = 'UNSTABLE'
                        currentBuild.description = "Completed with errors"
                    } else if (updatesFound.size() > 0) {
                        currentBuild.description = "${updatesFound.size()} update(s) available"
                    } else {
                        currentBuild.description = "All services up to date"
                    }
                }
            }
        }
    }

    post {
        always {
            echo "Version check pipeline completed at ${new Date().format('MMM dd, yyyy HH:mm z')}"
        }
        failure {
            script {
                try {
                    flock(env.FLOCK_CREDENTIALS_ID, [
                        text: [
                            "❌ *Version Check Pipeline Failed*\n",
                            "The weekly version check encountered an unexpected error.",
                            "\n🔗 ${env.BUILD_URL}",
                            "📅 _${new Date().format('MMM dd, yyyy HH:mm z')}_"
                        ].join('\n')
                    ])
                } catch (Exception e) {
                    echo "Failed to send failure notification: ${e.message}"
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Helper: build a consistent error-result map so every catch block is DRY.
// ---------------------------------------------------------------------------
def makeErrorResult(String productName, String errorMessage) {
    return [
        productName    : productName,
        currentVersion : 'Unknown',
        latestVersion  : 'Unknown',
        updateAvailable: false,
        error          : errorMessage
    ]
}
