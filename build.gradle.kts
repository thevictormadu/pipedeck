import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.intellij.platform")
}

kotlin {
    jvmToolchain(25)
    // Oldest supported IDE is 2025.1 (build 251): it runs on Java 21 and bundles the Kotlin 2.1 standard library
    // (decision 80). Build with JDK 25, but emit Java 21 bytecode and use only Kotlin 2.1 library APIs.
    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
        apiVersion = KotlinVersion.KOTLIN_2_1
        // No compatibility stubs for platform interface defaults (some are @Internal in 2025.1–2025.2).
        jvmDefault = JvmDefaultMode.NO_COMPATIBILITY
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

// Local builds use an installed IDE (-Ppipedeck.ideDir, default Rider). Where none is installed (CI), IntelliJ IDEA
// [ciIdeVersion] is downloaded instead, which also runs the platform smoke tests.
val ideDir: String = providers.gradleProperty("pipedeck.ideDir").orElse("/Applications/Rider.app").get()
val localIde = file(ideDir).exists()
val ciIdeVersion: String = providers.gradleProperty("pipedeck.ciIdeVersion").orElse("2026.3.1").get()

dependencies {
    testImplementation("junit:junit:4.13.2")

    intellijPlatform {
        // Compile and run against the locally installed Rider (see docs/compatibility.md).
        if (localIde) local(ideDir) else create(IntelliJPlatformType.IntellijIdeaUltimate, ciIdeVersion)
        // Optional at runtime (see plugin.xml): current Git roots and branches for "My branch".
        bundledPlugin("Git4Idea")
        // Optional at runtime: kubectl commands typed into a Terminal tab (decision 75).
        bundledPlugin("org.jetbrains.plugins.terminal")
        testFramework(TestFrameworkType.Platform)
        pluginVerifier()
    }
}

intellijPlatform {
    pluginConfiguration {
        // Marketplace title: "for Concourse CI" so Concourse users find it (decision 79).
        name = "PipeDeck for Concourse CI"
        version = project.version.toString()
        ideaVersion {
            sinceBuild = "251"
            untilBuild = provider { null }
        }
    }
    pluginVerification {
        ignoredProblemsFile = layout.projectDirectory.file("verifier-ignored-problems.txt")
        ides {
            if (file("/Applications/Rider.app").exists()) local("/Applications/Rider.app")
            if (file("/Applications/IntelliJ IDEA.app").exists()) local("/Applications/IntelliJ IDEA.app")
            else create(IntelliJPlatformType.IntellijIdeaUltimate, ciIdeVersion)
            // Oldest supported releases (downloaded once into the Gradle cache).
            create(IntelliJPlatformType.IntellijIdeaCommunity, "2025.1")
            create(IntelliJPlatformType.IntellijIdeaCommunity, "2025.2")
            create(IntelliJPlatformType.IntellijIdeaUltimate, "2025.3")
        }
    }
    // Release workflow only (.github/workflows/release.yml): the Marketplace token comes from a repository secret.
    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
        channels = listOf("default")
    }
}

// Rider's backend cannot host platform light tests (it needs a Solution), so the platform smoke test runs
// only when an IntelliJ IDEA installation is supplied: ./gradlew test -Ppipedeck.ideDir="/Applications/IntelliJ IDEA.app"
tasks.test {
    if (localIde && ideDir.contains("Rider")) exclude("**/NavigationSmokeTest*")
    // -Ppipedeck.snapshotDir=/tmp/shots makes the smoke test save offscreen renders of the panels as PNGs.
    providers.gradleProperty("pipedeck.snapshotDir").orNull?.let { systemProperty("pipedeck.snapshotDir", it) }
    // -Ppipedeck.kubeScope=CONTEXT/NAMESPACE runs the read-only kubectl check against an owner-approved namespace.
    providers.gradleProperty("pipedeck.kubeScope").orNull?.let { systemProperty("pipedeck.kubeScope", it) }
    // -Ppipedeck.liveBuild=TARGET/BUILD_ID reads that build's commits through the Concourse API (read-only GETs).
    providers.gradleProperty("pipedeck.liveBuild").orNull?.let { systemProperty("pipedeck.liveBuild", it) }
}

// Open the bundled sample folder in the sandbox IDE (override with -Ppipedeck.project=/path).
tasks.runIde {
    args = listOf(providers.gradleProperty("pipedeck.project").orElse(layout.projectDirectory.dir("sample-project").asFile.absolutePath).get())
}

// Manual check on the oldest supported IDE: ./gradlew runIde251 (IntelliJ IDEA Community 2025.1).
intellijPlatformTesting.runIde.register("runIde251") {
    type = IntelliJPlatformType.IntellijIdeaCommunity
    version = "2025.1"
    task {
        args = listOf(layout.projectDirectory.dir("sample-project").asFile.absolutePath)
    }
}
