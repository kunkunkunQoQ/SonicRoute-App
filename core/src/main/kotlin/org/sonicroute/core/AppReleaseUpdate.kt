package org.sonicroute.core

import java.util.Locale

/**
 * Single source of truth for SonicRoute Android official GitHub repository and release endpoints.
 */
object SonicRouteRepository {
    const val OWNER = "kunkunkunQoQ"
    const val ANDROID_REPO = "SonicRoute-App"
    const val DISPLAY_REPO = "$OWNER/$ANDROID_REPO"
    const val GITHUB_URL = "https://github.com/$OWNER/$ANDROID_REPO"
    const val RELEASES_URL = "$GITHUB_URL/releases"
    const val RELEASES_API_URL = "https://api.github.com/repos/$OWNER/$ANDROID_REPO/releases?per_page=20"
    const val SUPPORT_URL = "https://afdian.com/a/koukou021"

    fun isSafeHttpsUrl(url: String): Boolean {
        val host = extractHttpsHost(url) ?: return false
        return host.contains('.') && !host.startsWith('.') && !host.endsWith('.')
    }

    fun isSafeGitHubPageUrl(url: String): Boolean {
        val host = extractHttpsHost(url) ?: return false
        return host == "github.com" || host == "www.github.com"
    }

    fun isSafeSupportUrl(url: String): Boolean {
        val host = extractHttpsHost(url) ?: return false
        return host == "afdian.com" || host == "www.afdian.com"
    }

    fun isSafeGitHubApiUrl(url: String): Boolean {
        val host = extractHttpsHost(url) ?: return false
        return host == "api.github.com"
    }

    private fun extractHttpsHost(url: String): String? {
        val trimmed = url.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true)) return null
        val rest = trimmed.substring("https://".length)
        if (rest.isEmpty() || rest.any { it.isWhitespace() || it.code < 0x20 }) return null
        val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty() || authority.contains('@') || authority.contains(':')) return null
        return authority.lowercase(Locale.ROOT)
    }
}

/**
 * Semantic-style version parser and comparator supporting Android and GitHub release tag formats
 * (e.g. "1.1", "v1.1.0", "android-v1.2-rc.1", "1.2.0-beta2+build.4").
 */
data class AppVersion(
    val numbers: List<Long>,
    val prerelease: List<String>,
    val buildMetadata: String?,
    val normalized: String
) : Comparable<AppVersion> {

    val isPrerelease: Boolean get() = prerelease.isNotEmpty()

    override fun compareTo(other: AppVersion): Int {
        val maxLen = maxOf(numbers.size, other.numbers.size)
        for (i in 0 until maxLen) {
            val a = numbers.getOrElse(i) { 0L }
            val b = other.numbers.getOrElse(i) { 0L }
            if (a != b) return a.compareTo(b)
        }
        if (!isPrerelease && !other.isPrerelease) return 0
        if (!isPrerelease) return 1
        if (!other.isPrerelease) return -1

        val preLen = minOf(prerelease.size, other.prerelease.size)
        for (i in 0 until preLen) {
            val cmp = comparePrereleaseIdentifier(prerelease[i], other.prerelease[i])
            if (cmp != 0) return cmp
        }
        return prerelease.size.compareTo(other.prerelease.size)
    }

    companion object {
        private val NON_ANDROID_PREFIXES = listOf(
            "windows-", "windows_", "windows/",
            "win-", "win_", "win/",
            "win32-", "win32_", "win64-", "win64_",
            "desktop-", "desktop_", "desktop/",
            "pc-", "pc_", "pc/",
            "macos-", "macos_", "linux-", "linux_"
        )

        private val ANDROID_PREFIXES = listOf(
            "sonicroute-android-", "sonicroute_android_",
            "sonicroute-app-", "sonicroute_app_",
            "android-", "android_", "android/",
            "app-", "app_", "app/"
        )

        fun parse(raw: String): AppVersion? {
            var text = raw.trim()
            if (text.isEmpty()) return null
            val lower = text.lowercase(Locale.ROOT)
            if (NON_ANDROID_PREFIXES.any { lower.startsWith(it) }) return null
            for (prefix in ANDROID_PREFIXES) {
                if (lower.startsWith(prefix)) {
                    text = text.substring(prefix.length)
                    break
                }
            }
            if ((text.startsWith('v') || text.startsWith('V')) && text.length > 1 && text[1] in '0'..'9') {
                text = text.substring(1)
            }
            if (text.isEmpty()) return null

            val plusIndex = text.indexOf('+')
            val buildMetadata: String?
            val withoutBuild: String
            if (plusIndex >= 0) {
                buildMetadata = text.substring(plusIndex + 1)
                if (buildMetadata.isEmpty() || buildMetadata.any { it.isWhitespace() }) return null
                withoutBuild = text.substring(0, plusIndex)
            } else {
                buildMetadata = null
                withoutBuild = text
            }

            val dashIndex = withoutBuild.indexOf('-')
            val corePart: String
            val prereleasePart: String?
            if (dashIndex >= 0) {
                corePart = withoutBuild.substring(0, dashIndex)
                prereleasePart = withoutBuild.substring(dashIndex + 1)
                if (prereleasePart.isEmpty()) return null
            } else {
                corePart = withoutBuild
                prereleasePart = null
            }

            val rawSegments = corePart.split('.')
            if (rawSegments.isEmpty() || rawSegments.size > 4) return null
            val numbers = ArrayList<Long>(rawSegments.size)
            for (seg in rawSegments) {
                if (seg.isEmpty() || !seg.all { it in '0'..'9' }) return null
                val parsed = seg.toLongOrNull() ?: return null
                if (parsed < 0L) return null
                numbers += parsed
            }

            val prerelease = if (prereleasePart == null) {
                emptyList()
            } else {
                val ids = prereleasePart.split('.')
                if (ids.any { it.isEmpty() || !it.all { ch -> ch in '0'..'9' || ch in 'A'..'Z' || ch in 'a'..'z' || ch == '-' } }) {
                    return null
                }
                ids
            }

            val normalizedCore = rawSegments.joinToString(".")
            val normalized = if (prerelease.isEmpty()) normalizedCore else "$normalizedCore-${prerelease.joinToString(".")}"
            return AppVersion(numbers, prerelease, buildMetadata, normalized)
        }

        private fun comparePrereleaseIdentifier(a: String, b: String): Int {
            val aNum = a.takeIf { it.all { ch -> ch in '0'..'9' } }?.toLongOrNull()
            val bNum = b.takeIf { it.all { ch -> ch in '0'..'9' } }?.toLongOrNull()
            if (aNum != null && bNum != null) return aNum.compareTo(bNum)
            if (aNum != null) return -1
            if (bNum != null) return 1

            val aSplit = splitAlphaNumericSuffix(a)
            val bSplit = splitAlphaNumericSuffix(b)
            if (aSplit != null && bSplit != null) {
                val prefixCmp = aSplit.first.compareTo(bSplit.first, ignoreCase = true)
                if (prefixCmp != 0) return prefixCmp
                return aSplit.second.compareTo(bSplit.second)
            }
            return a.compareTo(b, ignoreCase = true)
        }

        private fun splitAlphaNumericSuffix(id: String): Pair<String, Long>? {
            var digitStart = id.length
            while (digitStart > 0 && id[digitStart - 1] in '0'..'9') digitStart--
            if (digitStart == 0 || digitStart == id.length) return null
            val prefix = id.substring(0, digitStart)
            if (!prefix.all { it in 'A'..'Z' || it in 'a'..'z' || it == '-' }) return null
            val num = id.substring(digitStart).toLongOrNull() ?: return null
            return prefix to num
        }
    }
}

data class GitHubReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val contentType: String? = null,
    val sizeBytes: Long = 0L,
    val state: String? = null
)

data class GitHubRelease(
    val tagName: String,
    val name: String,
    val body: String,
    val htmlUrl: String,
    val draft: Boolean,
    val prerelease: Boolean,
    val publishedAt: String? = null,
    val assets: List<GitHubReleaseAsset> = emptyList()
)

data class AndroidReleaseInfo(
    val version: AppVersion,
    val tagName: String,
    val title: String,
    val releaseNotes: String,
    val downloadPageUrl: String,
    val apkAsset: GitHubReleaseAsset,
    val prerelease: Boolean,
    val publishedAt: String? = null
)

sealed interface UpdateCheckOutcome {
    data class UpToDate(
        val currentVersion: String,
        val latestAndroidVersion: String
    ) : UpdateCheckOutcome

    data class UpdateAvailable(
        val currentVersion: String,
        val release: AndroidReleaseInfo
    ) : UpdateCheckOutcome

    data object NetworkError : UpdateCheckOutcome
    data class RateLimited(val retryAfterSeconds: Long? = null) : UpdateCheckOutcome
    data object NoAndroidRelease : UpdateCheckOutcome
    data class NoMatchingApk(val releaseVersion: String, val tagName: String) : UpdateCheckOutcome
    data class ServerError(val statusCode: Int) : UpdateCheckOutcome
    data object InvalidResponse : UpdateCheckOutcome
}

object GitHubReleaseParser {
    fun parseReleasesJson(bytes: ByteArray): List<GitHubRelease> {
        val root = StrictJson.parseUtf8(bytes)
        if (root !is JsonArray) {
            throw StrictJsonException("Expected JSON array of GitHub releases")
        }
        val releases = ArrayList<GitHubRelease>(root.items.size)
        for (item in root.items) {
            val obj = item as? JsonObject ?: throw StrictJsonException("Expected release JSON object")
            val tagName = obj.optionalString("tag_name") ?: continue
            val name = obj.optionalString("name").orEmpty()
            val body = obj.optionalString("body").orEmpty()
            val htmlUrl = obj.optionalString("html_url").orEmpty()
            val draft = obj.optionalBool("draft") ?: false
            val prerelease = obj.optionalBool("prerelease") ?: false
            val publishedAt = obj.optionalString("published_at")
            val assets = parseAssets(obj["assets"])
            releases += GitHubRelease(
                tagName = tagName,
                name = name,
                body = body,
                htmlUrl = htmlUrl,
                draft = draft,
                prerelease = prerelease,
                publishedAt = publishedAt,
                assets = assets
            )
        }
        return releases
    }

    fun parseErrorMessage(bytes: ByteArray?): String? {
        if (bytes == null || bytes.isEmpty()) return null
        return runCatching {
            val obj = StrictJson.parseUtf8(bytes) as? JsonObject ?: return null
            obj.optionalString("message")
        }.getOrNull()
    }

    private fun parseAssets(value: JsonValue?): List<GitHubReleaseAsset> {
        val array = value as? JsonArray ?: return emptyList()
        val result = ArrayList<GitHubReleaseAsset>(array.items.size)
        for (item in array.items) {
            val obj = item as? JsonObject ?: continue
            val name = obj.optionalString("name") ?: continue
            val downloadUrl = obj.optionalString("browser_download_url").orEmpty()
            val contentType = obj.optionalString("content_type")
            val sizeBytes = (obj["size"] as? JsonNumber)?.toLongExactOrNull() ?: 0L
            val state = obj.optionalString("state")
            result += GitHubReleaseAsset(
                name = name,
                downloadUrl = downloadUrl,
                contentType = contentType,
                sizeBytes = sizeBytes,
                state = state
            )
        }
        return result
    }

    private fun JsonObject.optionalString(key: String): String? = when (val value = this[key]) {
        is JsonString -> value.value
        else -> null
    }

    private fun JsonObject.optionalBool(key: String): Boolean? = when (val value = this[key]) {
        is JsonBool -> value.value
        else -> null
    }
}

object AppUpdateEvaluator {
    private val KNOWN_ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
    private val DESKTOP_ASSET_EXTENSIONS = listOf(".exe", ".msi", ".msix", ".msixbundle", ".dmg", ".appimage", ".deb")
    private val NON_ANDROID_TOKENS = setOf("windows", "win32", "win64", "desktop", "msix", "legacy", "lite")
    private val ANDROID_TOKENS = setOf("android", "apk")

    fun evaluateHttpResponse(
        statusCode: Int,
        headers: Map<String, String>,
        body: ByteArray?,
        currentVersion: String,
        includePrerelease: Boolean = false,
        dedicatedAndroidRepo: Boolean = true,
        supportedAbis: List<String> = emptyList(),
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L
    ): UpdateCheckOutcome {
        val lowerHeaders = headers.entries.associate { (k, v) -> k.lowercase(Locale.ROOT) to v.trim() }
        val retryAfter = parseRetryAfterSeconds(lowerHeaders, nowEpochSeconds)
        if (statusCode == 429) {
            return UpdateCheckOutcome.RateLimited(retryAfter)
        }
        if (statusCode == 403) {
            val remaining = lowerHeaders["x-ratelimit-remaining"]
            val message = GitHubReleaseParser.parseErrorMessage(body)
            val rateLimited = remaining == "0" ||
                lowerHeaders.containsKey("retry-after") ||
                message?.contains("rate limit", ignoreCase = true) == true
            return if (rateLimited) UpdateCheckOutcome.RateLimited(retryAfter) else UpdateCheckOutcome.ServerError(statusCode)
        }
        if (statusCode !in 200..299) {
            return UpdateCheckOutcome.ServerError(statusCode)
        }
        if (body == null || body.isEmpty()) {
            return UpdateCheckOutcome.InvalidResponse
        }
        val releases = try {
            GitHubReleaseParser.parseReleasesJson(body)
        } catch (_: StrictJsonException) {
            return UpdateCheckOutcome.InvalidResponse
        }
        return evaluateReleases(
            releases = releases,
            currentVersion = currentVersion,
            includePrerelease = includePrerelease,
            dedicatedAndroidRepo = dedicatedAndroidRepo,
            supportedAbis = supportedAbis
        )
    }

    fun evaluateReleases(
        releases: List<GitHubRelease>,
        currentVersion: String,
        includePrerelease: Boolean = false,
        dedicatedAndroidRepo: Boolean = true,
        supportedAbis: List<String> = emptyList()
    ): UpdateCheckOutcome {
        val current = AppVersion.parse(currentVersion) ?: return UpdateCheckOutcome.InvalidResponse

        data class Candidate(
            val release: GitHubRelease,
            val version: AppVersion,
            val isPrerelease: Boolean,
            val matchedApk: GitHubReleaseAsset?
        )

        val candidates = ArrayList<Candidate>()
        for (release in releases) {
            if (release.draft) continue
            val parsedVersion = AppVersion.parse(release.tagName) ?: continue
            val isPrerelease = release.prerelease || parsedVersion.isPrerelease
            if (!includePrerelease && isPrerelease) continue

            val matchedApk = selectMatchingApk(release.assets, supportedAbis)
            val isAndroid = classifyAsAndroidRelease(release, matchedApk != null, dedicatedAndroidRepo)
            if (!isAndroid) continue

            candidates += Candidate(release, parsedVersion, isPrerelease, matchedApk)
        }

        if (candidates.isEmpty()) {
            return UpdateCheckOutcome.NoAndroidRelease
        }

        val best = candidates.maxWith(
            Comparator<Candidate> { a, b ->
                val cmp = a.version.compareTo(b.version)
                if (cmp != 0) return@Comparator cmp
                val apkCmp = (a.matchedApk != null).compareTo(b.matchedApk != null)
                if (apkCmp != 0) return@Comparator apkCmp
                (a.release.publishedAt.orEmpty()).compareTo(b.release.publishedAt.orEmpty())
            }
        )

        val apk = best.matchedApk ?: return UpdateCheckOutcome.NoMatchingApk(
            releaseVersion = best.version.normalized,
            tagName = best.release.tagName
        )

        return if (best.version > current) {
            val pageUrl = best.release.htmlUrl
                .takeIf { SonicRouteRepository.isSafeGitHubPageUrl(it) }
                ?: SonicRouteRepository.RELEASES_URL
            UpdateCheckOutcome.UpdateAvailable(
                currentVersion = current.normalized,
                release = AndroidReleaseInfo(
                    version = best.version,
                    tagName = best.release.tagName,
                    title = best.release.name.ifBlank { best.release.tagName },
                    releaseNotes = normalizeReleaseNotes(best.release.body),
                    downloadPageUrl = pageUrl,
                    apkAsset = apk,
                    prerelease = best.isPrerelease,
                    publishedAt = best.release.publishedAt
                )
            )
        } else {
            UpdateCheckOutcome.UpToDate(
                currentVersion = current.normalized,
                latestAndroidVersion = best.version.normalized
            )
        }
    }

    fun selectMatchingApk(
        assets: List<GitHubReleaseAsset>,
        supportedAbis: List<String> = emptyList()
    ): GitHubReleaseAsset? {
        val normalizedAbis = supportedAbis.map { it.lowercase(Locale.ROOT) }
        val eligible = assets.filter { asset ->
            val lowerName = asset.name.lowercase(Locale.ROOT)
            if (!lowerName.endsWith(".apk")) return@filter false
            if (!SonicRouteRepository.isSafeHttpsUrl(asset.downloadUrl)) return@filter false
            if (!asset.state.isNullOrBlank() && !asset.state.equals("uploaded", ignoreCase = true)) return@filter false
            if (isExcludedApkName(lowerName)) return@filter false
            val detectedAbi = detectAbiInFilename(lowerName)
            if (detectedAbi != null && normalizedAbis.isNotEmpty() && detectedAbi !in normalizedAbis) return@filter false
            true
        }
        if (eligible.isEmpty()) return null
        return eligible.maxByOrNull { asset -> scoreApkAsset(asset.name.lowercase(Locale.ROOT), normalizedAbis) }
    }

    private fun classifyAsAndroidRelease(
        release: GitHubRelease,
        hasMatchedApk: Boolean,
        dedicatedAndroidRepo: Boolean
    ): Boolean {
        val hasAnyApk = release.assets.any { it.name.lowercase(Locale.ROOT).endsWith(".apk") }
        val hasDesktopAsset = !hasAnyApk && release.assets.any { asset ->
            val lower = asset.name.lowercase(Locale.ROOT)
            lower == "sonicroute-update.json" ||
                DESKTOP_ASSET_EXTENSIONS.any { lower.endsWith(it) } ||
                (lower.endsWith(".zip") && hasNonAndroidMarker(lower) && !hasAndroidMarker(lower))
        }
        if (hasDesktopAsset) return false

        val metadata = "${release.tagName} ${release.name}"
        val hasAndroidMarker = hasAndroidMarker(metadata)
        val hasNonAndroidMarker = hasNonAndroidMarker(metadata)
        if (hasNonAndroidMarker && !hasAndroidMarker && !hasAnyApk) return false

        if (hasMatchedApk) return true
        if (hasAnyApk) return true
        if (hasAndroidMarker) return true
        return dedicatedAndroidRepo && !hasNonAndroidMarker
    }

    private fun hasAndroidMarker(text: String): Boolean {
        if (text.contains("安卓")) return true
        return tokenizeAscii(text).any { it in ANDROID_TOKENS }
    }

    private fun hasNonAndroidMarker(text: String): Boolean {
        if (text.contains("桌面版") || text.contains("电脑版")) return true
        return tokenizeAscii(text).any { it in NON_ANDROID_TOKENS }
    }

    private fun tokenizeAscii(text: String): List<String> {
        val tokens = ArrayList<String>()
        val sb = StringBuilder()
        for (ch in text) {
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9') {
                sb.append(ch.lowercaseChar())
            } else if (sb.isNotEmpty()) {
                tokens += sb.toString()
                sb.setLength(0)
            }
        }
        if (sb.isNotEmpty()) tokens += sb.toString()
        return tokens
    }

    private fun isExcludedApkName(lowerName: String): Boolean {
        val tokens = tokenizeAscii(lowerName.removeSuffix(".apk"))
        return "androidtest" in tokens || "unsigned" in tokens || "debug" in tokens
    }

    private fun detectAbiInFilename(lowerName: String): String? =
        KNOWN_ABIS.firstOrNull { abi ->
            lowerName.contains("-$abi") || lowerName.contains("_$abi") || lowerName.contains(".$abi")
        }

    private fun scoreApkAsset(lowerName: String, normalizedAbis: List<String>): Int {
        var score = 0
        if (lowerName.contains("sonicroute")) score += 100
        if (lowerName.contains("android")) score += 50
        val abi = detectAbiInFilename(lowerName)
        if (abi == null) {
            score += 20 // Universal APK
        } else if (normalizedAbis.isNotEmpty()) {
            val idx = normalizedAbis.indexOf(abi)
            if (idx >= 0) score += 30 - idx
        }
        return score
    }

    private fun parseRetryAfterSeconds(lowerHeaders: Map<String, String>, nowEpochSeconds: Long): Long? {
        lowerHeaders["retry-after"]?.toLongOrNull()?.takeIf { it > 0L }?.let { return it }
        val resetEpoch = lowerHeaders["x-ratelimit-reset"]?.toLongOrNull() ?: return null
        val diff = resetEpoch - nowEpochSeconds
        return diff.takeIf { it > 0L }
    }

    fun normalizeReleaseNotes(raw: String, maxChars: Int = 8000): String {
        val unified = raw.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (unified.length <= maxChars) return unified
        return unified.substring(0, maxChars).trimEnd() + "\n…"
    }
}
