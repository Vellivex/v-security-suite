import com.android.build.api.variant.BuildConfigField
import groovy.json.JsonSlurper
import java.net.URI
import java.net.URISyntaxException
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import javax.inject.Inject

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// The universal release carries both complete native stacks in one installable APK.
val universalApk = providers.gradleProperty("messengerUniversalApk")
    .map { it.toBooleanStrict() }
    .orElse(false)

// Exercise the actual web clients with local provider fixtures only in the Android test APK.
abstract class PrepareHostedInboxTestAssets : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val clients: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @get:Inject
    abstract val fileSystem: FileSystemOperations

    @TaskAction
    fun copyClients() {
        fileSystem.sync {
            from(clients)
            into(outputDirectory)
        }
    }
}

val hostedInboxTestAssets = tasks.register<PrepareHostedInboxTestAssets>("prepareHostedInboxTestAssets") {
    clients.from(rootProject.file("../../../web/mail-ui.js"), rootProject.file("../../../web/sms-ui.js"))
}

// Resolve the exact production library at build time. The preparation script verifies
// the published JAR and AAR, removes desktop and test binaries and keeps attribution.
val protectedOutput = layout.buildDirectory.dir("generated/protectedMessaging")
val prepareProtectedMessaging = tasks.register<Exec>("prepareProtectedMessaging") {
    val script = rootProject.file("prepare-protected.py")
    inputs.file(script)
    outputs.dir(protectedOutput)
    commandLine("python3", "-IB", script.absolutePath, protectedOutput.get().asFile.absolutePath)
}

// The Android JAR deliberately has no desktop binaries. Host unit tests load
// only the production native resource for this JVM from the same pinned input.
val protectedHostJar = layout.buildDirectory.file("generated/protectedHostTest/host-protocol.jar")
val prepareProtectedHostTest = tasks.register<Exec>("prepareProtectedHostTest") {
    dependsOn(prepareProtectedMessaging)
    val script = rootProject.file("prepare-protected.py")
    val arch = providers.systemProperty("os.arch").get().replace("x86_64", "amd64")
    val native = System.mapLibraryName("signal_jni_" + arch)
    inputs.file(script)
    inputs.property("hostLibrary", native)
    outputs.file(protectedHostJar)
    commandLine("python3", "-IB", script.absolutePath, "--host-test", native, protectedHostJar.get().asFile.absolutePath)
}

// A separate app ID lets alpha testers retain their installed data and signer.
// The unsigned production candidate cannot inherit the alpha update channel.
val productionCandidate = providers.gradleProperty("messengerProductionCandidate")
    .map { it.toBooleanStrict() }.orElse(false).get()
android {
    namespace = "com.vellivex.messenger"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.vellivex.messenger"
        minSdk = 26
        targetSdk = 36
        versionCode = 60
        versionName = if (productionCandidate) "0.1.0-rc60" else "0.1.0-alpha60"
        if (universalApk.get()) {
            ndk { abiFilters += setOf("arm64-v8a", "x86_64") }
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".alpha"
            versionNameSuffix = "-test"
            buildConfigField("String", "PRODUCTION_SERVER_URL", "\"https://messenger.vellivex.com\"")
        }
        release {
            if (!productionCandidate) applicationIdSuffix = ".alpha"
            isDebuggable = false
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    splits {
        abi {
            isEnable = !universalApk.get()
            reset()
            include("arm64-v8a", "x86_64")
            isUniversalApk = false
        }
    }
    packaging { resources.excludes += setOf("META-INF/AL2.0", "META-INF/LGPL2.1") }
    sourceSets.getByName("main").jniLibs.srcDir(protectedOutput.map { it.dir("jni") })
    sourceSets.getByName("main").assets.srcDir(protectedOutput.map { it.dir("assets") })
    // The device interoperability test loads the browser implementation from its original source.
    sourceSets.getByName("androidTest").assets.srcDir(rootProject.file("../../vault"))
    // Full loopback acceptance builds can pin their own ephemeral issuer. Only its public key is packaged.
    providers.gradleProperty("messengerEmergencyFixturePublic").orNull?.let {
        sourceSets.getByName("debug").assets.srcDir(file(it))
    }
    testOptions { unitTests.isReturnDefaultValues = true }
}

val releaseServerUrl = providers.gradleProperty("messengerProductionServerUrl").orElse("").map { value ->
    val message = "Set -PmessengerProductionServerUrl to the HTTPS origin of the Vellivex messaging service for release builds."
    val uri = try {
        URI(value.trim())
    } catch (_: URISyntaxException) {
        throw GradleException(message)
    }
    val host = uri.host
    require(
        uri.scheme == "https" && host != null && uri.userInfo == null &&
            uri.rawPath in listOf("", "/") && uri.rawQuery == null && uri.rawFragment == null &&
            (uri.port == -1 || uri.port in 1..65_535),
    ) { message }
    val origin = URI("https", null, host, uri.port, null, null, null).toASCIIString()
    require(!productionCandidate || origin == "https://messenger.vellivex.com") {
        "Production candidates require the approved service origin."
    }
    origin
}

androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        variant.androidTest?.sources?.assets?.addGeneratedSourceDirectory(
            hostedInboxTestAssets, PrepareHostedInboxTestAssets::outputDirectory,
        )
    }
    onVariants(selector().withBuildType("release")) { variant ->
        checkNotNull(variant.buildConfigFields).put("PRODUCTION_SERVER_URL", releaseServerUrl.map { url ->
            BuildConfigField("String", "\"$url\"", "HTTPS origin for the Vellivex messaging service")
        })
    }
}

// The custom SDK is a complete AAR with matching generated Kotlin and native code.
// Falling back to upstream's unextended AAR would omit peer-device verification.
val matrixSdkAar = providers.gradleProperty("matrixSdkAar")
    .map { rootProject.file(it) }
    .getOrElse(rootProject.file("../sdk/build/vellivex-matrix-sdk-26.11.05-vellivex.1.aar"))
require(matrixSdkAar.isFile) {
    "Build ../sdk/build.sh first, or supply -PmatrixSdkAar=/absolute/path/vellivex-matrix-sdk.aar"
}

// A local SDK AAR has no transitive POM. Its Android TLS verifier needs the
// matching, production-only JVM support component from the pinned Cargo.lock.
val androidPlatformPinsFile = rootProject.file("../sdk/android-platform.json")
val nativeSdkPinsFile = rootProject.file("../sdk/sources.json")
val androidPlatformPins = JsonSlurper().parse(androidPlatformPinsFile) as Map<*, *>
val androidPlatformArtifact = androidPlatformPins["android_support_artifact"] as String
val androidPlatformSupport = configurations.create("androidPlatformSupport") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}
dependencies { add(androidPlatformSupport.name, "$androidPlatformArtifact@aar") }
val verifyAndroidPlatformSupport = tasks.register("verifyAndroidPlatformSupport") {
    inputs.file(androidPlatformPinsFile)
    inputs.file(nativeSdkPinsFile)
    inputs.files(androidPlatformSupport)
    doLast {
        val nativePins = JsonSlurper().parse(nativeSdkPinsFile) as Map<*, *>
        val nativeSource = nativePins["rust_sdk"] as Map<*, *>
        check(androidPlatformPins["rust_sdk_commit"] == nativeSource["commit"]) {
            "Review Android TLS support when changing the pinned native SDK."
        }
        val actual = androidPlatformSupport.singleFile.inputStream().use { input ->
            val hash = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(16_384)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                hash.update(buffer, 0, count)
            }
            hash.digest().joinToString("") { "%02x".format(it) }
        }
        check(actual == androidPlatformPins["android_support_aar_sha256"]) {
            "The Android TLS support AAR differs from the reviewed pin."
        }
    }
}
tasks.named("preBuild").configure { dependsOn(verifyAndroidPlatformSupport) }

// The embedded widget runs inside a privileged, room-scoped Matrix widget bridge.
// Verify the exact AAR that supplies its JavaScript and encryption worker before packaging it.
val elementCallWidget = configurations.create("elementCallWidget") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}
val verifyElementCallWidget = tasks.register("verifyElementCallWidget") {
    inputs.files(elementCallWidget)
    doLast {
        val sha256 = MessageDigest.getInstance("SHA-256")
        DigestInputStream(elementCallWidget.singleFile.inputStream(), sha256).use {
            it.transferTo(OutputStream.nullOutputStream())
        }
        val actual = sha256.digest().joinToString("") { "%02x".format(it) }
        check(actual == "96fea12691c89376134d44d632a77b799356b39ec83496c4f49bfa40faae3db7") {
            "Element Call widget AAR differs from the reviewed release."
        }
    }
}
tasks.named("preBuild").configure { dependsOn(verifyElementCallWidget) }

// Keep the standalone release snapshot intact and build its routing engine with
// Messenger-specific receipt checks, notification target and packet-history policy.
abstract class PrepareMessengerGuard : Exec() {
    @get:OutputDirectory
    abstract val javaOutput: DirectoryProperty
}

val prepareMessengerGuard = tasks.register<PrepareMessengerGuard>("prepareMessengerGuard") {
    val source = rootProject.file("../../vguard/app/src/main/java/app/vguard/firewall")
    val adapter = rootProject.file("vguard/prepare.py")
    inputs.files(adapter, rootProject.file("vguard/messenger-guard.patch"),
        source.resolve("GuardService.java"), source.resolve("RuleStore.java"))
    javaOutput.set(layout.buildDirectory.dir("generated/source/vguard"))
    doFirst { commandLine("python3", adapter, source, javaOutput.get().asFile) }
}
androidComponents {
    onVariants { variant ->
        variant.sources.java?.addGeneratedSourceDirectory(prepareMessengerGuard, PrepareMessengerGuard::javaOutput)
    }
}

abstract class GenerateDebugNetworkSecurity : Exec() {
    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty
}
val generateDebugNetworkSecurity = tasks.register<GenerateDebugNetworkSecurity>("generateDebugNetworkSecurity") {
    dependsOn(verifyAndroidPlatformSupport)
    val generator = rootProject.file("generate-debug-network-security.py")
    val conferenceCa = providers.gradleProperty("messengerConferenceFixtureCa").orNull?.let { file(it) }
    inputs.property("includeConferenceFixtureCa", conferenceCa != null)
    if (conferenceCa != null) inputs.file(conferenceCa)
    inputs.file(generator)
    inputs.file(androidPlatformPinsFile)
    inputs.files(androidPlatformSupport)
    outputDirectory.set(layout.buildDirectory.dir("generated/res/debugNetworkSecurity"))
    doFirst {
        commandLine(
            "python3", generator.absolutePath,
            "--aar", androidPlatformSupport.singleFile.absolutePath,
            "--pins", androidPlatformPinsFile.absolutePath,
            "--output-dir", outputDirectory.get().asFile.absolutePath,
        )
        if (conferenceCa != null) args("--conference-ca-der", conferenceCa.absolutePath)
    }
}
androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        variant.sources.res?.addGeneratedSourceDirectory(
            generateDebugNetworkSecurity, GenerateDebugNetworkSecurity::outputDirectory,
        )
    }
}

dependencies {
    implementation(files(protectedOutput.map { it.file("protocol.jar") }).builtBy(prepareProtectedMessaging))
    implementation(files(matrixSdkAar))
    add(elementCallWidget.name, "io.element.android:element-call-embedded:0.28.2@aar")
    implementation(files(elementCallWidget))
    implementation("$androidPlatformArtifact@aar")
    // File-based AARs do not carry Maven transitive dependency resolution.
    implementation("net.java.dev.jna:jna:5.18.1@aar")
    implementation("androidx.annotation:annotation:1.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.work:work-runtime:2.10.1")
    implementation("androidx.biometric:biometric:1.1.0")
    // FragmentActivity must forward ActivityResultRegistry request codes and permission results.
    implementation("androidx.fragment:fragment:1.8.9")
    implementation("androidx.webkit:webkit:1.14.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation(platform("androidx.compose:compose-bom:2025.10.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.google.crypto.tink:tink-android:1.24.0")
    testRuntimeOnly(files(protectedHostJar).builtBy(prepareProtectedHostTest))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.10.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

tasks.named("preBuild").configure { dependsOn(prepareProtectedMessaging) }
