import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.intellij.platform")
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    testImplementation("junit:junit:4.13.2")

    intellijPlatform {
        // Compile and run against the locally installed Rider (see docs/compatibility.md).
        local(providers.gradleProperty("pipedeck.ideDir").orElse("/Applications/Rider.app"))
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
            sinceBuild = "262"
            untilBuild = provider { null }
        }
    }
    pluginVerification {
        ignoredProblemsFile = layout.projectDirectory.file("verifier-ignored-problems.txt")
        ides {
            local("/Applications/Rider.app")
            if (file("/Applications/IntelliJ IDEA.app").exists()) local("/Applications/IntelliJ IDEA.app")
        }
    }
}

// Rider's backend cannot host platform light tests (it needs a Solution), so the platform smoke test runs
// only when an IntelliJ IDEA installation is supplied: ./gradlew test -Ppipedeck.ideDir="/Applications/IntelliJ IDEA.app"
tasks.test {
    val ide = providers.gradleProperty("pipedeck.ideDir").orElse("/Applications/Rider.app").get()
    if (ide.contains("Rider")) exclude("**/NavigationSmokeTest*")
    // -Ppipedeck.snapshotDir=/tmp/shots makes the smoke test save offscreen renders of the panels as PNGs.
    providers.gradleProperty("pipedeck.snapshotDir").orNull?.let { systemProperty("pipedeck.snapshotDir", it) }
    // -Ppipedeck.kubeScope=CONTEXT/NAMESPACE runs the read-only kubectl check against an owner-approved namespace.
    providers.gradleProperty("pipedeck.kubeScope").orNull?.let { systemProperty("pipedeck.kubeScope", it) }
}

// Open the bundled sample folder in the sandbox IDE (override with -Ppipedeck.project=/path).
tasks.runIde {
    args = listOf(providers.gradleProperty("pipedeck.project").orElse(layout.projectDirectory.dir("sample-project").asFile.absolutePath).get())
}
