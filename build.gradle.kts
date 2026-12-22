import org.gradle.api.tasks.testing.Test
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.dokka)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    signing
}

apply(from = "gradle/setup.gradle.kts")

group = "com.ditchoom"
val isRunningOnGithub = System.getenv("GITHUB_REPOSITORY")?.isNotBlank() == true
val isMainBranchGithub = System.getenv("GITHUB_REF") == "refs/heads/main"

@Suppress("UNCHECKED_CAST")
val getNextVersion = project.extra["getNextVersion"] as (Boolean) -> Any
project.version = getNextVersion(!isRunningOnGithub).toString()

repositories {
    mavenCentral()
    google()
}

val hostOs = org.jetbrains.kotlin.konan.target.HostManager.host

kotlin {
    // Public API dump per host, as socket keeps it: api/macos on Apple hosts, api/linux on Linux.
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation {
        val host = if (hostOs.family.isAppleFamily) "macos" else "linux"
        referenceDumpDir.set(layout.projectDirectory.dir("api/$host"))
    }
    jvmToolchain(21)

    androidTarget {
        publishLibraryVariants("release")
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }
    jvm {
        // sans-io is Java 17 bytecode.
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }
    js {
        nodejs {
            testTask {
                useMocha {
                    timeout = if (project.hasProperty("integrationTests")) "3600s" else "30s"
                }
                // The browser tests dial a server the Karma config starts; Node has none.
                filter.excludeTestsMatching("*BrowserTest*")
            }
        }
        browser {
            testTask {
                // Only the tests written for a page: the Node-socket tests of common code cannot run in one.
                filter.includeTestsMatching("*BrowserTest*")
                useKarma { useChromeHeadless() }
            }
        }
    }

    // The Apple targets sans-io, http1 and buffer all publish.
    if (hostOs.family.isAppleFamily) {
        macosArm64()
        iosArm64()
        iosSimulatorArm64()
        tvosArm64()
        tvosSimulatorArm64()
        watchosSimulatorArm64()
    }

    if (hostOs == org.jetbrains.kotlin.konan.target.KonanTarget.LINUX_X64) {
        linuxX64()
        linuxArm64()
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        all {
            languageSettings.optIn("com.ditchoom.sansio.ExperimentalSansIoApi")
            languageSettings.optIn("com.ditchoom.io.ExperimentalIoApi")
            languageSettings.optIn("com.ditchoom.http.ExperimentalHttpApi")
            languageSettings.optIn("com.ditchoom.http.InternalHttpApi")
            languageSettings.optIn("kotlin.concurrent.atomics.ExperimentalAtomicApi")
        }
        commonMain.dependencies {
            api(libs.outcome)
            api(libs.sansio)
            api(libs.io)
            api(libs.sansio.call)
            api(libs.http.core)
            implementation(libs.http1)
            api(libs.buffer.sansio)
            api(libs.buffer.text)
            implementation(libs.buffer.compression.sansio)
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.sansio.testkit)
            implementation(libs.socket.network)
            implementation(libs.network.monitor)
        }
        val commonJvmMain by creating {
            dependsOn(commonMain.get())
        }
        jvmMain.get().dependsOn(commonJvmMain)
        androidMain.get().dependsOn(commonJvmMain)
        // Everything that is not a JVM deflates through buffer-compression's zlib bindings.
        val nonJvmMain by creating {
            dependsOn(commonMain.get())
        }
        jsMain.get().dependsOn(nonJvmMain)
        // Native inflates through buffer-compression too; JS has its own inflater (jsMain).
        nativeMain.get().dependsOn(nonJvmMain)
        // The Autobahn client and other integration runs dial real sockets.
        jvmTest.dependencies {
            implementation(libs.socket)
            // The compiler itself, to prove that tolerating masking does not compile (MaskingIsNotTolerableTest).
            implementation("org.jetbrains.kotlin:kotlin-compiler-embeddable:${libs.versions.kotlin.get()}")
        }
        val androidUnitTest by getting {
            dependencies {
                implementation(kotlin("test"))
            }
        }
    }
}

android {
    compileSdk = 37
    (this as com.android.build.api.dsl.LibraryExtension)
        .sourceSets
        .getByName("main")
        .manifest
        .srcFile("src/androidMain/AndroidManifest.xml")
    defaultConfig {
        minSdk = 23
    }
    namespace = "$group.websocket"
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Integration runs (Autobahn) are opt-in: -PintegrationTests. The fuzzingserver host comes from AUTOBAHN_HOST.
tasks.withType<Test>().configureEach {
    systemProperty("integrationTests", project.hasProperty("integrationTests").toString())
    System.getenv("AUTOBAHN_HOST")?.let { environment("AUTOBAHN_HOST", it) }
    System.getenv("AUTOBAHN_AGENT")?.let { environment("AUTOBAHN_AGENT", it) }
    System.getenv("AUTOBAHN_CASES")?.let { environment("AUTOBAHN_CASES", it) }
    System.getenv().filterKeys { it.startsWith("AUTOBAHN_") }.forEach { (k, v) -> environment(k, v) }
    // Gradle does not track a test's environment or system properties, so a second Autobahn run that differs only in
    // AUTOBAHN_TAKEOVER (or -PintegrationTests) was reported UP-TO-DATE and never ran. Declare each as an input.
    inputs.property("integrationTests", project.hasProperty("integrationTests"))
    System.getenv().filterKeys { it.startsWith("AUTOBAHN_") }.forEach { (k, v) -> inputs.property("env.$k", v) }
    maxHeapSize = "1g"
    // Integration runs only: extra JVM flags for the test JVM, e.g. -XX:MaxDirectMemorySize=64m.
    System.getenv("AUTOBAHN_JVM_ARGS")?.let { jvmArgs(it.split(" ").filter(String::isNotBlank)) }
}

// --- Publishing ---
// Full POM per module (name/description/url/license/scm/developers), matching socket/buffer — Maven
// Central rejects deployments missing any of these. Module-specific keys (artifactName/libraryName/
// libraryDescription) come from this module's gradle.properties; shared keys (siteUrl/gitUrl/license*/
// developer*) are inherited from the root gradle.properties via `by project`.

val publishedGroupId: String by project
val libraryName: String by project
val artifactName: String by project
val libraryDescription: String by project
val siteUrl: String by project
val gitUrl: String by project
val licenseName: String by project
val licenseUrl: String by project
val developerOrg: String by project
val developerName: String by project
val developerEmail: String by project
val developerId: String by project

project.group = publishedGroupId

val signingInMemoryKey = project.findProperty("signingInMemoryKey")
val signingInMemoryKeyPassword = project.findProperty("signingInMemoryKeyPassword")
val shouldSignAndPublish = isMainBranchGithub && signingInMemoryKey is String && signingInMemoryKeyPassword is String

if (shouldSignAndPublish) {
    signing {
        useInMemoryPgpKeys(signingInMemoryKey as String, signingInMemoryKeyPassword as String)
        sign(publishing.publications)
    }
}

mavenPublishing {
    if (shouldSignAndPublish) {
        publishToMavenCentral()
        signAllPublications()
    }

    coordinates(publishedGroupId, artifactName, project.version.toString())

    pom {
        name.set(libraryName)
        description.set(libraryDescription)
        url.set(siteUrl)
        licenses {
            license {
                name.set(licenseName)
                url.set(licenseUrl)
            }
        }
        developers {
            developer {
                id.set(developerId)
                name.set(developerName)
                email.set(developerEmail)
            }
        }
        organization {
            name.set(developerOrg)
        }
        scm {
            connection.set(gitUrl)
            developerConnection.set(gitUrl)
            url.set(siteUrl)
        }
    }
}

// The allocation gate again with C1 only: a zero that holds only thanks to C2's escape analysis is not a zero.
val jvmTestC1 by tasks.registering(Test::class) {
    val jvmTest = tasks.named<Test>("jvmTest").get()
    testClassesDirs = jvmTest.testClassesDirs
    classpath = jvmTest.classpath
    javaLauncher.set(jvmTest.javaLauncher)
    jvmArgs("-XX:TieredStopAtLevel=1")
    // -PallocJfr=<file>: record allocation sites, to find what a red gate allocates.
    providers.gradleProperty("allocJfr").orNull?.let { jvmArgs("-XX:StartFlightRecording=settings=profile,filename=$it") }
    filter { includeTestsMatching("*AllocationGate*") }
}

// Kotlin 2.5 wraps the continuation of every tail-call suspend function (one with no state machine of its own) in an
// async-stack-trace entry for debuggers: an Object[] of its arguments, boxed, on every call. The call is an identity at
// run time, but the array is allocated wherever the JIT does not remove it (C1, Android): 64 B a QoS 0 publish on the
// C1 allocation lane. Every JVM compilation opts out, as socket's do; a debugger loses a frame on a tail-call function.
allprojects {
    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().configureEach {
        compilerOptions.freeCompilerArgs.add("-XXLanguage:-WrapContinuationForTailCallFunctions")
    }
}

ktlint {
    // 1.5.0's parser refuses a context parameter (`context(memory: BufferFactory)`), which the engines now declare.
    version.set("1.8.0")
}
