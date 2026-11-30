plugins {
    kotlin("jvm")
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

val checkConnectionShortcuts by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Checks connection notification directions, session binding and one-use action tickets."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.sonicroute.core.ConnectionShortcutsCheckKt")
}

val checkPermissionState by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Checks permission state, capability revision, lease & audio math on the JVM."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.sonicroute.core.PermissionStateCheckKt")
}

val checkSrapVectors by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Checks SRAP v1.0 golden framing & strict JSON vectors independently on the JVM."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.sonicroute.core.SrapVectorCheckKt")
    val vectors = rootProject.layout.projectDirectory.file("docs/protocol-fixtures/srap-v1.txt")
    inputs.file(vectors)
    args(vectors.asFile.absolutePath)
}

val checkMediaTransport by tasks.registering(JavaExec::class) {
    group = "verification"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.sonicroute.core.MediaTransportCheckKt")
    val vectors = rootProject.layout.projectDirectory.file("docs/protocol-fixtures/srap-pcm-v1.txt")
    val mediaState = rootProject.layout.projectDirectory.file("docs/protocol-fixtures/srap-media-state-v1.txt")
    inputs.files(vectors, mediaState, rootProject.layout.projectDirectory.file("docs/protocol-fixtures/srap-capture-v1.txt"))
    args(vectors.asFile.absolutePath, mediaState.asFile.absolutePath)
}

tasks.check { dependsOn(checkMediaTransport) }

val checkSrapTlsIntegration by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Checks SRAP v1.0 TLS 1.3/1.2 pairing, mTLS, dispatch, capability sync, revocation & cleanup."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.sonicroute.core.SrapTlsIntegrationCheckKt")
    val vectors = rootProject.layout.projectDirectory.file("docs/protocol-fixtures/srap-business-v1.txt")
    inputs.file(vectors)
    args(vectors.asFile.absolutePath)
}

val checkSrapAliasIntegration by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Checks SRAP alias transcripts, real loopback mTLS, cleanup, invitations and durable trust."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.sonicroute.core.SrapAliasIntegrationCheckKt")
    val vectors = rootProject.layout.projectDirectory.file("docs/protocol-fixtures/srap-alias-v1.txt")
    inputs.file(vectors)
    args(vectors.asFile.absolutePath)
}

val checkConnectionLifecycle by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Checks 4-layer lifecycle separation, Wi-Fi recovery, power gating & stop semantics."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.sonicroute.core.ConnectionLifecycleCheckKt")
}

val checkNativeAppRouteEvidence by tasks.registering(JavaExec::class) {
    group = "verification"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.sonicroute.core.NativeAppRouteEvidenceCheckKt")
}
tasks.check { dependsOn(checkNativeAppRouteEvidence) }

val checkLocalVolumeRules by tasks.registering(JavaExec::class) {
    group = "verification"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.sonicroute.core.LocalVolumeRulesCheckKt")
}

tasks.check { dependsOn(checkLocalVolumeRules) }

val checkSrapDisplay by tasks.registering(JavaExec::class) {
    group = "verification"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.sonicroute.core.SrapDisplayCheckKt")
    val vectors = rootProject.layout.projectDirectory.file("docs/protocol-fixtures/srap-business-v1.txt")
    inputs.file(vectors)
    args(vectors.asFile.absolutePath)
}
tasks.check { dependsOn(checkSrapDisplay) }

val checkAppReleaseUpdate by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Checks version comparison, Android release recognition, APK matching and GitHub update errors."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.sonicroute.core.AppReleaseUpdateCheckKt")
}

tasks.check {
    dependsOn(
        checkPermissionState,
        checkSrapVectors,
        checkSrapTlsIntegration,
        checkSrapAliasIntegration,
        checkConnectionLifecycle,
        checkAppReleaseUpdate
    )
}
val checkCompatibilityEventLog by tasks.registering(JavaExec::class) {
    group = "verification"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.sonicroute.core.CompatibilityEventLogCheckKt")
}
tasks.check { dependsOn(checkCompatibilityEventLog) }
