package version.utils

/**
 * Utility methods for comparing and reporting software versions.
 *
 * All methods are @NonCPS so this class is safe to call from both regular
 * Groovy code and Jenkins CPS-transformed pipeline scripts without risking
 * a NotSerializableException.
 */
class VersionUtils implements Serializable {

    /**
     * Returns true when {@code candidate} is strictly newer than {@code current}.
     *
     * Versions are compared segment-by-segment after splitting on '.'.
     * Both two-part (MAJOR.MINOR) and three/four-part (MAJOR.MINOR.PATCH[.BUILD])
     * formats are supported.  Missing trailing segments are treated as zero, so
     * "2024.3" is considered equal to "2024.3.0".
     *
     * Examples:
     *   isNewerVersion("2024.4.100",  "2024.3.9876") → true
     *   isNewerVersion("2024.3.9876", "2024.3.9876") → false
     *   isNewerVersion("2024.3.9875", "2024.3.9876") → false
     *
     * @param candidate  Version string to test (the "latest available" version)
     * @param current    Version string to compare against (the currently installed version)
     * @return true if candidate > current
     */
    @NonCPS
    static boolean isNewerVersion(String candidate, String current) {
        if (!candidate || !current) return false
        try {
            def a = candidate.tokenize('.').collect { it.toInteger() }
            def b = current.tokenize('.').collect  { it.toInteger() }

            // Pad shorter list with zeros so both have the same length
            def maxLen = Math.max(a.size(), b.size())
            while (a.size() < maxLen) a << 0
            while (b.size() < maxLen) b << 0

            for (int i = 0; i < maxLen; i++) {
                if (a[i] > b[i]) return true
                if (a[i] < b[i]) return false
            }
            return false  // equal
        } catch (Exception e) {
            return false
        }
    }

    /**
     * Formats a version-check result map into a human-readable report string.
     *
     * Expected map keys (all optional — missing keys are shown as 'N/A'):
     *   productName, currentVersion, latestVersion, updateAvailable, error
     *
     * @param result  Map produced by a checkXxxVersion step
     * @return        Multi-line report string suitable for echo / logging
     */
    @NonCPS
    static String formatVersionReport(Map result) {
        def lines = [
            "=== ${result.productName ?: 'Unknown Product'} Version Report ===",
            "  Current version : ${result.currentVersion ?: 'N/A'}",
            "  Latest version  : ${result.latestVersion  ?: 'N/A'}",
            "  Update available: ${result.updateAvailable ? 'YES' : 'NO'}",
        ]
        if (result.error) {
            lines << "  Error           : ${result.error}"
        }
        lines << "================================================="
        return lines.join('\n')
    }
}
