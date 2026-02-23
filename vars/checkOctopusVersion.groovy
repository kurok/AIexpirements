import version.utils.VersionUtils
import groovy.json.JsonSlurperClassic

/**
 * Checks the current and latest available version of Octopus Deploy.
 *
 * Both the current version and the latest available version (including build
 * number) are obtained from the local Octopus Deploy server REST API:
 *   - current version  : GET /api            → .Version
 *   - latest available : GET /api/serverstatus → .MaximumAvailableVersionCoveredByLicense
 *
 * @param params.serverUrl             Octopus Deploy server URL (required)
 * @param params.apiKeyCredentialsId   Jenkins credentials ID for the Octopus API key (required)
 * @param params.silent                Suppress console output when true (optional, default false)
 * @return Map with keys: productName, currentVersion, latestVersion,
 *                        updateAvailable, downloadUrl, error
 */
def call(Map params = [:]) {
    def serverUrl           = params.serverUrl
    def apiKeyCredentialsId = params.apiKeyCredentialsId
    def silent              = params.silent ?: false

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
    // All version data comes from the local Octopus server API            //
    // ------------------------------------------------------------------ //
    try {
        if (!silent) echo "Checking Octopus Deploy version from server: ${serverUrl}"

        withCredentials([string(credentialsId: apiKeyCredentialsId, variable: 'OCTOPUS_API_KEY')]) {
            try {
                // --- Server status: latest available version + upgrade flags ---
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
                    echo "IsUpgradeAvailable: ${statusJson.IsUpgradeAvailable}"
                    echo "MaximumAvailableVersionCoveredByLicense: ${statusJson.MaximumAvailableVersionCoveredByLicense}"
                    echo "MaintenanceExpires: ${statusJson.MaintenanceExpires}"
                }

                // --- Current version from API root ---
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

                if (isValidVersion(currentVersion)) {
                    result.currentVersion = currentVersion
                    if (!silent) echo "Current Octopus Deploy version: ${result.currentVersion}"
                } else {
                    // Fallback: read version from response headers
                    if (!silent) echo "Version not in API root body; falling back to server headers…"
                    def headResponse = httpRequest(
                        url              : "${serverUrl}",
                        httpMode         : 'HEAD',
                        timeout          : 60,
                        validResponseCodes: '200,302,403',
                        ignoreSslErrors  : true
                    )
                    def headerVersion = extractHeaderVersion(headResponse.headers)
                    if (isValidVersion(headerVersion)) {
                        result.currentVersion = headerVersion
                        if (!silent) echo "Current Octopus Deploy version (from header): ${result.currentVersion}"
                    } else {
                        result.error = 'Could not determine current Octopus version from server'
                        if (!silent) echo "Error: ${result.error}"
                        return result
                    }
                }

                // --- Latest available version + build from server status ---
                // MaximumAvailableVersionCoveredByLicense is in YYYY.MINOR.BUILD format
                // and represents the highest version the server is aware of and licensed for.
                def latestVersion = statusJson.MaximumAvailableVersionCoveredByLicense?.toString()?.trim()

                if (isValidVersion(latestVersion)) {
                    result.latestVersion   = latestVersion
                    // Honour the server's own upgrade flag when present; fall back to
                    // a semantic comparison in case the flag is null/false.
                    result.updateAvailable = statusJson.IsUpgradeAvailable ?:
                            VersionUtils.isNewerVersion(latestVersion, result.currentVersion)

                    if (!silent) {
                        echo "Latest Octopus Deploy version (covered by license): ${result.latestVersion}"
                        echo "Update available: ${result.updateAvailable ? 'YES' : 'NO'}"
                        if (statusJson.MaintenanceExpires) {
                            echo "Maintenance expires: ${statusJson.MaintenanceExpires}"
                        }
                        if (statusJson.IsMajorMinorUpgrade) {
                            echo "Major/minor upgrade available: YES"
                        }
                    }
                } else {
                    result.error = "Invalid or missing latest version in server response: '${latestVersion ?: 'null'}'"
                    if (!silent) echo "Error: ${result.error}"
                }

            } catch (Exception e) {
                result.error = "Could not retrieve Octopus Deploy version via server API: ${e.message}"
                if (!silent) echo "Error: ${result.error}"
                return result
            }
        } // end withCredentials

    } catch (Exception e) {
        result.error = "Unexpected error during Octopus version check: ${e.message}"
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
// @NonCPS helpers — pure data operations; must NOT call any CPS pipeline steps.
// Groovy's =~ operator returns java.util.regex.Matcher which is not
// serializable, so any method that calls .find() / .group() must be @NonCPS
// to avoid NotSerializableException during pipeline checkpointing.
// ---------------------------------------------------------------------------

/** Returns true when the string looks like a valid MAJOR.MINOR.PATCH version. */
@NonCPS
private boolean isValidVersion(String v) {
    return v && v ==~ /^\d+\.\d+\.\d+(\.\d+)?$/
}

/**
 * Extracts the Octopus version string from the HTTP response headers map.
 * Checks both 'octopus-node' and 'Octopus-Node' header names since
 * different proxy/reverse-proxy setups may normalise the casing.
 * Header value format: "OctopusDeploy;version=2024.3.9876;instanceId=…"
 */
@NonCPS
private String extractHeaderVersion(Map headers) {
    def raw = (headers['octopus-node'] ?: headers['Octopus-Node'])?.getAt(0)
    if (!raw) return null
    def m = raw =~ /version=(\d+\.\d+\.\d+(?:\.\d+)?)/
    return m.find() ? m.group(1) : null
}
