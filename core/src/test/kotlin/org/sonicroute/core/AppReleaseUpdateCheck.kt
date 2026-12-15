package org.sonicroute.core

fun main() {
    checkRepositoryUrls()
    checkVersionParsingAndComparison()
    checkAndroidReleaseRecognition()
    checkPrereleaseFiltering()
    checkApkMatchingAndAbi()
    checkHttpAndErrorHandling()
    println("All app release update checks passed")
}

private fun checkRepositoryUrls() {
    check(SonicRouteRepository.GITHUB_URL == "https://github.com/kunkunkunQoQ/SonicRoute-App")
    check(SonicRouteRepository.RELEASES_API_URL.startsWith("https://api.github.com/repos/kunkunkunQoQ/SonicRoute-App/releases"))
    check(SonicRouteRepository.isSafeGitHubPageUrl("https://github.com/kunkunkunQoQ/SonicRoute-App/releases/tag/v1.1"))
    check(!SonicRouteRepository.isSafeGitHubPageUrl("http://github.com/kunkunkunQoQ/SonicRoute-App"))
    check(!SonicRouteRepository.isSafeGitHubPageUrl("https://evil.example/github.com/kunkunkunQoQ/SonicRoute-App"))
    check(!SonicRouteRepository.isSafeGitHubPageUrl("https://github.com@evil.example/releases"))
    check(!SonicRouteRepository.isSafeGitHubPageUrl("javascript:alert(1)"))
    check(SonicRouteRepository.isSafeHttpsUrl("https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.1/SonicRoute-Android-v1.1.apk"))
    check(!SonicRouteRepository.isSafeHttpsUrl("http://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.1/SonicRoute-Android-v1.1.apk"))
    check(SonicRouteRepository.SUPPORT_URL == "https://afdian.com/a/koukou021")
    check(SonicRouteRepository.isSafeSupportUrl(SonicRouteRepository.SUPPORT_URL))
    check(!SonicRouteRepository.isSafeSupportUrl("http://afdian.com/a/koukou021"))
    check(!SonicRouteRepository.isSafeSupportUrl("https://evil.example/afdian.com/a/koukou021"))
    check(!SonicRouteRepository.isSafeSupportUrl("https://afdian.com@evil.example/a/koukou021"))
}

private fun checkVersionParsingAndComparison() {
    val v10 = requireNotNull(AppVersion.parse("v1.0"))
    val v11 = requireNotNull(AppVersion.parse("1.1"))
    val v110 = requireNotNull(AppVersion.parse("1.1.0"))
    val v12 = requireNotNull(AppVersion.parse("v1.2"))
    val v110Major = requireNotNull(AppVersion.parse("v1.10"))
    val v20 = requireNotNull(AppVersion.parse("2.0"))

    check(v10 < v11)
    check(v11.compareTo(v110) == 0)
    check(v11 < v12)
    check(v12 < v110Major)
    check(v110Major < v20)

    // Pre-release ordering & build metadata invariance
    val alpha = requireNotNull(AppVersion.parse("1.2-alpha.1"))
    val beta1 = requireNotNull(AppVersion.parse("1.2-beta.1"))
    val beta2 = requireNotNull(AppVersion.parse("1.2-beta.2"))
    val beta10 = requireNotNull(AppVersion.parse("1.2-beta.10"))
    val rc2 = requireNotNull(AppVersion.parse("1.2-rc2"))
    val rc10 = requireNotNull(AppVersion.parse("1.2-rc10"))
    val stableBuildA = requireNotNull(AppVersion.parse("1.2+20261128"))
    val stableBuildB = requireNotNull(AppVersion.parse("1.2+20261129"))

    check(alpha.isPrerelease && beta1.isPrerelease && !v12.isPrerelease)
    check(alpha < beta1)
    check(beta1 < beta2)
    check(beta2 < beta10)
    check(beta10 < rc2)
    check(rc2 < rc10)
    check(rc10 < v12)
    check(stableBuildA.compareTo(v12) == 0)
    check(stableBuildA.compareTo(stableBuildB) == 0)

    // Android prefixed tags parse; Windows prefixed tags are rejected
    check(AppVersion.parse("android-v1.2.3")?.normalized == "1.2.3")
    check(AppVersion.parse("SonicRoute-Android-v1.3")?.normalized == "1.3")
    check(AppVersion.parse("windows-v2.0") == null)
    check(AppVersion.parse("win-v2.00") == null)
    check(AppVersion.parse("desktop-v2.0") == null)
    check(AppVersion.parse("latest") == null)
    check(AppVersion.parse("") == null)
    check(AppVersion.parse("v1..2") == null)
    check(AppVersion.parse("1.2-") == null)
}

private fun checkAndroidReleaseRecognition() {
    val androidV10 = GitHubRelease(
        tagName = "v1.0",
        name = "SonicRoute android 1.0",
        body = "Initial Android release",
        htmlUrl = "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/tag/v1.0",
        draft = false,
        prerelease = false,
        publishedAt = "2026-11-28T07:59:21Z",
        assets = listOf(
            GitHubReleaseAsset(
                name = "SHA256SUMS.txt",
                downloadUrl = "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.0/SHA256SUMS.txt",
                state = "uploaded"
            ),
            GitHubReleaseAsset(
                name = "SonicRoute-Android-v1.0.apk",
                downloadUrl = "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.0/SonicRoute-Android-v1.0.apk",
                contentType = "application/vnd.android.package-archive",
                sizeBytes = 3_498_606L,
                state = "uploaded"
            )
        )
    )
    val windowsV200 = GitHubRelease(
        tagName = "v2.00",
        name = "v2.00",
        body = "Windows Full & Lite release",
        htmlUrl = "https://github.com/kunkunkunQoQ/SonicRoute/releases/tag/v2.00",
        draft = false,
        prerelease = false,
        publishedAt = "2026-11-28T09:00:00Z",
        assets = listOf(
            GitHubReleaseAsset("SHA256SUMS.txt", "https://github.com/kunkunkunQoQ/SonicRoute/releases/download/v2.00/SHA256SUMS.txt", state = "uploaded"),
            GitHubReleaseAsset("SonicRoute-update.json", "https://github.com/kunkunkunQoQ/SonicRoute/releases/download/v2.00/SonicRoute-update.json", state = "uploaded"),
            GitHubReleaseAsset("SonicRoute-v2.00-x64.exe", "https://github.com/kunkunkunQoQ/SonicRoute/releases/download/v2.00/SonicRoute-v2.00-x64.exe", state = "uploaded")
        )
    )
    val androidV12 = GitHubRelease(
        tagName = "v1.2",
        name = "SonicRoute 安卓版 1.2",
        body = "## 更新内容\r\n- 修复问题\r\n- 优化性能\r\n",
        htmlUrl = "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/tag/v1.2",
        draft = false,
        prerelease = false,
        publishedAt = "2026-12-01T10:00:00Z",
        assets = listOf(
            GitHubReleaseAsset("SonicRoute-Android-v1.2.apk", "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.2/SonicRoute-Android-v1.2.apk", state = "uploaded")
        )
    )

    // Current 1.1 against live-like v1.0 -> UpToDate
    val upToDate = AppUpdateEvaluator.evaluateReleases(listOf(androidV10), currentVersion = "1.1")
    check(upToDate == UpdateCheckOutcome.UpToDate("1.1", "1.0"))

    // Windows-only releases must NEVER be treated as Android update or UpToDate
    val windowsOnly = AppUpdateEvaluator.evaluateReleases(listOf(windowsV200), currentVersion = "1.1")
    check(windowsOnly == UpdateCheckOutcome.NoAndroidRelease)

    // Windows Legacy zip-only release must also be excluded
    val windowsLegacyZip = GitHubRelease(
        tagName = "v1.36",
        name = "v1.36",
        body = "Windows Legacy",
        htmlUrl = "https://github.com/kunkunkunQoQ/SonicRoute/releases/tag/v1.36",
        draft = false,
        prerelease = false,
        assets = listOf(
            GitHubReleaseAsset("SHA256SUMS.txt", "https://github.com/kunkunkunQoQ/SonicRoute/releases/download/v1.36/SHA256SUMS.txt", state = "uploaded"),
            GitHubReleaseAsset("SonicRoute-v1.36-Legacy-x64.zip", "https://github.com/kunkunkunQoQ/SonicRoute/releases/download/v1.36/SonicRoute-v1.36-Legacy-x64.zip", state = "uploaded")
        )
    )
    check(AppUpdateEvaluator.evaluateReleases(listOf(windowsLegacyZip), currentVersion = "1.1") == UpdateCheckOutcome.NoAndroidRelease)

    // Mixed Windows v2.00 + Android v1.0 against current 1.1 -> ignores Windows v2.00, sees Android v1.0 -> UpToDate
    val mixedOld = AppUpdateEvaluator.evaluateReleases(listOf(windowsV200, androidV10), currentVersion = "1.1")
    check(mixedOld == UpdateCheckOutcome.UpToDate("1.1", "1.0"))

    // Mixed Windows v2.00 + Android v1.2 against current 1.1 -> picks Android v1.2, not Windows v2.00
    val mixedNew = AppUpdateEvaluator.evaluateReleases(listOf(windowsV200, androidV12, androidV10), currentVersion = "1.1")
    check(mixedNew is UpdateCheckOutcome.UpdateAvailable)
    check(mixedNew.currentVersion == "1.1")
    check(mixedNew.release.version.normalized == "1.2")
    check(mixedNew.release.apkAsset.name == "SonicRoute-Android-v1.2.apk")
    check(mixedNew.release.releaseNotes == "## 更新内容\n- 修复问题\n- 优化性能")

    // Out-of-order releases (older patch published after newer minor) still pick highest version
    val outOfOrder = AppUpdateEvaluator.evaluateReleases(listOf(androidV10, androidV12), currentVersion = "1.1")
    check(outOfOrder is UpdateCheckOutcome.UpdateAvailable && outOfOrder.release.version.normalized == "1.2")

    // Empty releases -> NoAndroidRelease, never UpToDate
    check(AppUpdateEvaluator.evaluateReleases(emptyList(), currentVersion = "1.1") == UpdateCheckOutcome.NoAndroidRelease)
}

private fun checkPrereleaseFiltering() {
    val stable10 = GitHubRelease(
        tagName = "v1.0",
        name = "SonicRoute android 1.0",
        body = "Stable",
        htmlUrl = "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/tag/v1.0",
        draft = false,
        prerelease = false,
        assets = listOf(GitHubReleaseAsset("SonicRoute-Android-v1.0.apk", "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.0/SonicRoute-Android-v1.0.apk", state = "uploaded"))
    )
    val preFlagged = GitHubRelease(
        tagName = "v1.2",
        name = "SonicRoute android 1.2 beta",
        body = "Beta",
        htmlUrl = "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/tag/v1.2",
        draft = false,
        prerelease = true,
        assets = listOf(GitHubReleaseAsset("SonicRoute-Android-v1.2.apk", "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.2/SonicRoute-Android-v1.2.apk", state = "uploaded"))
    )
    val preTagged = GitHubRelease(
        tagName = "v1.3-rc.1",
        name = "SonicRoute android 1.3 rc1",
        body = "RC",
        htmlUrl = "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/tag/v1.3-rc.1",
        draft = false,
        prerelease = false, // Even if GitHub checkbox was unchecked, semver suffix marks prerelease!
        assets = listOf(GitHubReleaseAsset("SonicRoute-Android-v1.3-rc.1.apk", "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.3-rc.1/SonicRoute-Android-v1.3-rc.1.apk", state = "uploaded"))
    )
    val draft15 = GitHubRelease(
        tagName = "v1.5",
        name = "Draft",
        body = "Draft",
        htmlUrl = "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/tag/v1.5",
        draft = true,
        prerelease = false,
        assets = listOf(GitHubReleaseAsset("SonicRoute-Android-v1.5.apk", "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.5/SonicRoute-Android-v1.5.apk", state = "uploaded"))
    )

    // Default (includePrerelease = false): skips drafts, GitHub prereleases, and semver prereleases
    val defaultResult = AppUpdateEvaluator.evaluateReleases(listOf(draft15, preTagged, preFlagged, stable10), currentVersion = "1.1")
    check(defaultResult == UpdateCheckOutcome.UpToDate("1.1", "1.0"))

    // Only prereleases present with default stable-only mode -> NoAndroidRelease (never UpToDate!)
    check(AppUpdateEvaluator.evaluateReleases(listOf(preFlagged, preTagged, draft15), currentVersion = "1.1") == UpdateCheckOutcome.NoAndroidRelease)

    // Prerelease opt-in finds v1.3-rc.1
    val optIn = AppUpdateEvaluator.evaluateReleases(
        listOf(draft15, preTagged, preFlagged, stable10),
        currentVersion = "1.1",
        includePrerelease = true
    )
    check(optIn is UpdateCheckOutcome.UpdateAvailable && optIn.release.version.normalized == "1.3-rc.1")

    // Running prerelease 1.1-beta.1 sees stable 1.1 as an update
    val stable11 = stable10.copy(
        tagName = "v1.1",
        name = "SonicRoute android 1.1",
        assets = listOf(GitHubReleaseAsset("SonicRoute-Android-v1.1.apk", "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.1/SonicRoute-Android-v1.1.apk", state = "uploaded"))
    )
    val upgradeFromPre = AppUpdateEvaluator.evaluateReleases(listOf(stable11), currentVersion = "1.1-beta.1")
    check(upgradeFromPre is UpdateCheckOutcome.UpdateAvailable && upgradeFromPre.release.version.normalized == "1.1")
}

private fun checkApkMatchingAndAbi() {
    val noApkRelease = GitHubRelease(
        tagName = "v1.2",
        name = "SonicRoute android 1.2",
        body = "Forgot APK",
        htmlUrl = "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/tag/v1.2",
        draft = false,
        prerelease = false,
        assets = listOf(
            GitHubReleaseAsset("SHA256SUMS.txt", "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.2/SHA256SUMS.txt", state = "uploaded")
        )
    )
    val oldValid10 = GitHubRelease(
        tagName = "v1.0",
        name = "SonicRoute android 1.0",
        body = "Old",
        htmlUrl = "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/tag/v1.0",
        draft = false,
        prerelease = false,
        assets = listOf(
            GitHubReleaseAsset("SonicRoute-Android-v1.0.apk", "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.0/SonicRoute-Android-v1.0.apk", state = "uploaded")
        )
    )
    // Latest Android release lacks APK -> must report NoMatchingApk, NOT UpToDate via fallback to v1.0!
    check(AppUpdateEvaluator.evaluateReleases(listOf(noApkRelease, oldValid10), currentVersion = "1.1") == UpdateCheckOutcome.NoMatchingApk("1.2", "v1.2"))

    // Unsigned, debug, test, non-HTTPS, or non-uploaded APKs must not match
    val badApks = noApkRelease.copy(
        assets = listOf(
            GitHubReleaseAsset("app-release-unsigned.apk", "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.2/app-release-unsigned.apk", state = "uploaded"),
            GitHubReleaseAsset("app-debug.apk", "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.2/app-debug.apk", state = "uploaded"),
            GitHubReleaseAsset("app-debug-androidTest.apk", "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.2/app-debug-androidTest.apk", state = "uploaded"),
            GitHubReleaseAsset("SonicRoute-Android-v1.2.apk", "http://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.2/SonicRoute-Android-v1.2.apk", state = "uploaded"),
            GitHubReleaseAsset("SonicRoute-Android-v1.2-pending.apk", "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.2/SonicRoute-Android-v1.2-pending.apk", state = "starter")
        )
    )
    check(AppUpdateEvaluator.evaluateReleases(listOf(badApks), currentVersion = "1.1") == UpdateCheckOutcome.NoMatchingApk("1.2", "v1.2"))

    // ABI-specific APK matching
    val abiRelease = noApkRelease.copy(
        assets = listOf(
            GitHubReleaseAsset("SonicRoute-Android-v1.2-x86_64.apk", "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.2/SonicRoute-Android-v1.2-x86_64.apk", state = "uploaded"),
            GitHubReleaseAsset("SonicRoute-Android-v1.2-arm64-v8a.apk", "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.2/SonicRoute-Android-v1.2-arm64-v8a.apk", state = "uploaded")
        )
    )
    val armMatch = AppUpdateEvaluator.evaluateReleases(listOf(abiRelease), currentVersion = "1.1", supportedAbis = listOf("arm64-v8a", "armeabi-v7a"))
    check(armMatch is UpdateCheckOutcome.UpdateAvailable && armMatch.release.apkAsset.name == "SonicRoute-Android-v1.2-arm64-v8a.apk")

    val incompatibleAbi = AppUpdateEvaluator.evaluateReleases(
        listOf(noApkRelease.copy(assets = listOf(GitHubReleaseAsset("SonicRoute-Android-v1.2-x86_64.apk", "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.2/SonicRoute-Android-v1.2-x86_64.apk", state = "uploaded")))),
        currentVersion = "1.1",
        supportedAbis = listOf("arm64-v8a")
    )
    check(incompatibleAbi == UpdateCheckOutcome.NoMatchingApk("1.2", "v1.2"))
}

private fun checkHttpAndErrorHandling() {
    // Rate limit via 403 + X-RateLimit-Remaining: 0
    val rate403 = AppUpdateEvaluator.evaluateHttpResponse(
        statusCode = 403,
        headers = mapOf("X-RateLimit-Remaining" to "0", "X-RateLimit-Reset" to "2000"),
        body = """{"message":"API rate limit exceeded"}""".toByteArray(Charsets.UTF_8),
        currentVersion = "1.1",
        nowEpochSeconds = 1700
    )
    check(rate403 == UpdateCheckOutcome.RateLimited(300L))

    // Rate limit via 429 + Retry-After
    val rate429 = AppUpdateEvaluator.evaluateHttpResponse(
        statusCode = 429,
        headers = mapOf("Retry-After" to "60"),
        body = null,
        currentVersion = "1.1"
    )
    check(rate429 == UpdateCheckOutcome.RateLimited(60L))

    // Non-rate-limit 403 -> ServerError(403)
    val forbidden = AppUpdateEvaluator.evaluateHttpResponse(
        statusCode = 403,
        headers = mapOf("X-RateLimit-Remaining" to "50"),
        body = """{"message":"Forbidden"}""".toByteArray(Charsets.UTF_8),
        currentVersion = "1.1"
    )
    check(forbidden == UpdateCheckOutcome.ServerError(403))

    // 500 server error
    check(AppUpdateEvaluator.evaluateHttpResponse(500, emptyMap(), null, "1.1") == UpdateCheckOutcome.ServerError(500))

    // Malformed / non-array JSON -> InvalidResponse
    check(AppUpdateEvaluator.evaluateHttpResponse(200, emptyMap(), """{"tag_name":"v1.2"}""".toByteArray(), "1.1") == UpdateCheckOutcome.InvalidResponse)
    check(AppUpdateEvaluator.evaluateHttpResponse(200, emptyMap(), "not json".toByteArray(), "1.1") == UpdateCheckOutcome.InvalidResponse)

    // Full GitHub JSON payload parsing (mirrors live kunkunkunQoQ/SonicRoute-App release structure)
    val liveStyleJson = """
        [
          {
            "tag_name": "v1.2",
            "name": "SonicRoute 安卓版 1.2",
            "draft": false,
            "prerelease": false,
            "html_url": "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/tag/v1.2",
            "published_at": "2026-12-01T12:00:00Z",
            "body": "新增功能与修复",
            "assets": [
              {
                "name": "SHA256SUMS.txt",
                "content_type": "text/plain; charset=utf-8",
                "state": "uploaded",
                "size": 94,
                "browser_download_url": "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.2/SHA256SUMS.txt"
              },
              {
                "name": "SonicRoute-Android-v1.2.apk",
                "content_type": "application/vnd.android.package-archive",
                "state": "uploaded",
                "size": 3500000,
                "browser_download_url": "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.2/SonicRoute-Android-v1.2.apk"
              }
            ]
          }
        ]
    """.trimIndent().toByteArray(Charsets.UTF_8)
    val parsed = AppUpdateEvaluator.evaluateHttpResponse(200, emptyMap(), liveStyleJson, currentVersion = "1.1")
    check(parsed is UpdateCheckOutcome.UpdateAvailable)
    check(parsed.release.tagName == "v1.2")
    check(parsed.release.apkAsset.sizeBytes == 3_500_000L)
    check(parsed.release.downloadPageUrl == "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/tag/v1.2")

    // Untrusted html_url falls back to official releases URL
    val spoofedUrlJson = """
        [
          {
            "tag_name": "v1.2",
            "name": "SonicRoute android 1.2",
            "draft": false,
            "prerelease": false,
            "html_url": "https://evil.example/phish",
            "body": "Notes",
            "assets": [
              {
                "name": "SonicRoute-Android-v1.2.apk",
                "state": "uploaded",
                "size": 1000,
                "browser_download_url": "https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.2/SonicRoute-Android-v1.2.apk"
              }
            ]
          }
        ]
    """.trimIndent().toByteArray(Charsets.UTF_8)
    val sanitized = AppUpdateEvaluator.evaluateHttpResponse(200, emptyMap(), spoofedUrlJson, currentVersion = "1.1")
    check(sanitized is UpdateCheckOutcome.UpdateAvailable)
    check(sanitized.release.downloadPageUrl == SonicRouteRepository.RELEASES_URL)
}
