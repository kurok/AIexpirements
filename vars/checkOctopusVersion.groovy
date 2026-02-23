import version.utils.VersionUtils
import groovy.json.JsonSlurperClassic

/**
 * Checks the current and latest available version of Octopus Deploy.
 *
 * Current version : read from the local Octopus server REST API.
 * Latest version  : parsed from the public https://octopus.com/downloads page
 *                   so the result reflects the true publicly available release,
 *                   not the license-gated MaximumAvailableVersionCoveredByLicense
 *                   field returned by the server status API.
 *
 * @param params.serverUrl             Octopus Deploy server URL (required)
 * @param params.apiKeyCredentialsId   Jenkins credentials ID for the Octopus API key (required)
 * @param params.silent                Suppress console output when true (optional, default false)
 * @return Map with keys: productName, currentVersion, latestVersion,
 *                        updateAvailable, downloadUrl, error
 */
def call(Map params = [:]) {
    def serverUrl            = params.serverUrl
    def apiKeyCredentialsId  = params.apiKeyCredentialsId
    def silent               = params.silent ?: false

    def result = [
        productName    : 'Octopus Deploy',
        currentVersion : 'Unknown',
        latestVersion  : 'Unknown',
        updateAvailable: false,
        downloadUrl    : 'https://octopus.com/downloads',
        error          : ''
    ]

    // ------------------------------------------------------------------ //
    // Parameter validation                                                //
    // ------------------------------------------------------------------ //
    if (!serverUrl) {
        result.error = 'Server URL is required for Octopus version check'
        if (!silent) echo "Error: ${result.error}"
        return result
    }
    if (!apiKeyCredentialsId) {
        result.error = 'API Key credentials ID is required for Octopus version check'
        if (!silent) echo "Error: ${result.error}"
        return result
    }

    // ------------------------------------------------------------------ //
    // Step 1 — Current version from local Octopus server (unchanged)     //
    // ------------------------------------------------------------------ //
    try {
        if (!silent) echo "Checking Octopus Deploy version from server: ${serverUrl}"

        withCredentials([string(credentialsId: apiKeyCredentialsId, variable: 'OCTOPUS_API_KEY')]) {
            try {
                // Fetch server status (used only for informational logging below)
                def statusResponse = httpRequest(
                    url              : "${serverUrl}/api/serverstatus",
                    httpMode         : 'GET',
                    customHeaders    : [[name: 'X-Octopus-ApiKey', value: "${OCTOPUS_API_KEY}"]],
                    timeout          : 60,
                    validResponseCodes: '200',
                    ignoreSslErrors  : true
                )
                def statusJson = new JsonSlurperClassic().parseText(statusResponse.content)

                if (!silent) {
                    echo "IsUpgradeAvailable (server): ${statusJson.IsUpgradeAvailable}"
                    echo "MaintenanceExpires: ${statusJson.MaintenanceExpires}"
                }

                // Fetch current version from the API root
                def apiRootResponse = httpRequest(
                    url              : "${serverUrl}/api",
                    httpMode         : 'GET',
                    customHeaders    : [[name: 'X-Octopus-ApiKey', value: "${OCTOPUS_API_KEY}"]],
                    timeout          : 60,
                    validResponseCodes: '200',
                    ignoreSslErrors  : true
                )
                def apiRootJson = new JsonSlurperClassic().parseText(apiRootResponse.content)
                def currentVersion = apiRootJson.Version

                if (currentVersion && currentVersion ==~ /^\d+\.\d+\.\d+(\.\d+)?$/) {
                    result.currentVersion = currentVersion
                    if (!silent) echo "Current Octopus Deploy version: ${result.currentVersion}"
                } else {
                    // Fallback: inspect response headers for the version
                    if (!silent) echo "Version not found in API root body; falling back to server headers…"
                    def headResponse = httpRequest(
                        url              : "${serverUrl}",
                        httpMode         : 'HEAD',
                        timeout          : 60,
                        validResponseCodes: '200,302,403',
                        ignoreSslErrors  : true
                    )
                    def octopusNodeHeader = (headResponse.headers['octopus-node']
                                            ?: headResponse.headers['Octopus-Node'])?.getAt(0)
                    def headerVersion = octopusNodeHeader
                            ?.tokenize(';')
                            ?.find { it.trim().startsWith('version=') }
                            ?.split('=')?.last()?.trim()

                    if (headerVersion && headerVersion ==~ /^\d+\.\d+\.\d+(\.\d+)?$/) {
                        result.currentVersion = headerVersion
                        if (!silent) echo "Current Octopus Deploy version (from header): ${result.currentVersion}"
                    } else {
                        result.error = 'Could not determine current Octopus version from server'
                        if (!silent) echo "Error: ${result.error}"
                        return result
                    }
                }

                // Informational logging from server status (no longer used to set latestVersion)
                if (!silent && statusJson.IsMajorMinorUpgrade) {
                    echo "Note: a major/minor upgrade is available according to the server"
                }

            } catch (Exception e) {
                result.error = "Could not check current Octopus Deploy version via server API: ${e.message}"
                if (!silent) echo "Error: ${result.error}"
                return result
            }
        } // end withCredentials

    } catch (Exception e) {
        result.error = "Error during current-version check: ${e.message}"
        if (!silent) echo "Error: ${result.error}"
        return result
    }

    // ------------------------------------------------------------------ //
    // Step 2 — Latest version from https://octopus.com/downloads         //
    //                                                                     //
    // This is intentionally outside withCredentials: the public downloads //
    // page requires no authentication and gives the true latest release,  //
    // regardless of the license the local server holds.                   //
    // ------------------------------------------------------------------ //
    try {
        if (!silent) echo "Fetching latest version from https://octopus.com/downloads…"

        def downloadsResponse = httpRequest(
            url              : 'https://octopus.com/downloads',
            httpMode         : 'GET',
            timeout          : 60,
            validResponseCodes: '200',
            ignoreSslErrors  : false
        )

        def latestVersion = parseVersionFromHtml(downloadsResponse.content)

        if (latestVersion) {
            result.latestVersion    = latestVersion
            result.updateAvailable  = VersionUtils.isNewerVersion(latestVersion, result.currentVersion)
            if (!silent) {
                echo "Latest Octopus Deploy version (octopus.com/downloads): ${result.latestVersion}"
                echo "Update available: ${result.updateAvailable ? 'YES' : 'NO'}"
            }
        } else {
            result.error = 'Could not parse latest version from octopus.com/downloads'
            if (!silent) echo "Error: ${result.error}"
        }

    } catch (Exception e) {
        result.error = "Failed to fetch latest version from octopus.com/downloads: ${e.message}"
        if (!silent) echo "Error: ${result.error}"
    }

    // ------------------------------------------------------------------ //
    // Finalise                                                            //
    // ------------------------------------------------------------------ //
    if (!silent) {
        echo VersionUtils.formatVersionReport(result)
    }

    if (result.error) {
        def logFile    = 'octopus_version_check.log'
        def logContent = fileExists(logFile) ? readFile(logFile) : ''
        logContent    += "${new Date()}: ${result.error}\n"
        writeFile file: logFile, text: logContent
        archiveArtifacts artifacts: logFile, allowEmptyArchive: true
    }

    return result
}

// ---------------------------------------------------------------------------
// @NonCPS — pure data transformation; must NOT call any CPS pipeline steps.
//
// Tries three progressively less specific patterns so that the method stays
// resilient to minor page-structure changes on octopus.com/downloads.
//
// Priority 1 — filename in a download link:
//   …/OctopusServer.2024.3.9876-x64.msi   →  2024.3.9876
//   (most reliable; Octopus has used this naming convention for many years)
//
// Priority 2 — data-version attribute injected by the React front-end:
//   data-version="2024.3.9876"
//
// Priority 3 — bare year-based version token in visible text or JSON blobs:
//   e.g. "version":"2024.3.9876"  or  <span>2024.3.9876</span>
// ---------------------------------------------------------------------------
@NonCPS
private String parseVersionFromHtml(String html) {
    // Priority 1: version embedded in a download filename
    def m = html =~ /OctopusServer[._\-](\d+\.\d+\.\d+(?:\.\d+)?)/
    if (m.find()) return m.group(1)

    // Priority 2: explicit data-version attribute
    m = html =~ /data-version=["'](\d+\.\d+\.\d+(?:\.\d+)?)["']/
    if (m.find()) return m.group(1)

    // Priority 3: year-prefixed version token (YYYY.minor.patch)
    m = html =~ /\b(20\d{2}\.\d+\.\d+(?:\.\d+)?)\b/
    if (m.find()) return m.group(1)

    return null
}
