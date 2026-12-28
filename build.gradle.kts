import com.ncorti.ktfmt.gradle.tasks.KtfmtBaseTask
import java.nio.file.Files
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.changelog.Changelog
import org.jetbrains.changelog.markdownToHTML
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.tasks.PrepareSandboxTask

plugins {
    id("java") // Java support
    alias(libs.plugins.kotlin) // Kotlin support
    alias(libs.plugins.intelliJPlatform) // IntelliJ Platform Gradle Plugin
    alias(libs.plugins.changelog) // Gradle Changelog Plugin
    alias(libs.plugins.kover) // Gradle Kover Plugin
    alias(libs.plugins.ktfmt) // Kotlin formatting
}

group = providers.gradleProperty("pluginGroup").get()

version = providers.gradleProperty("pluginVersion").get()

// Set the JVM language level used to build the project.
kotlin { jvmToolchain(21) }

ktfmt { kotlinLangStyle() }

// Configure project's dependencies
repositories {
    mavenCentral()

    // IntelliJ Platform Gradle Plugin Repositories Extension - read more:
    // https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-repositories-extension.html
    intellijPlatform { defaultRepositories() }
}

// Dependencies are managed with Gradle version catalog - read more:
// https://docs.gradle.org/current/userguide/version_catalogs.html
dependencies {
    testImplementation(libs.archunit)
    testImplementation(libs.junit)

    // IntelliJ Platform Gradle Plugin Dependencies Extension - read more:
    // https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-dependencies-extension.html
    intellijPlatform {
        val localIdePath = providers.gradleProperty("localIdePath").orNull
        if (localIdePath != null) local(localIdePath)
        else intellijIdea(providers.gradleProperty("platformVersion"))
        bundledPlugin("com.intellij.modules.jcef")
        testFramework(TestFrameworkType.Platform)
    }
}

// Configure IntelliJ Platform Gradle Plugin - read more:
// https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-extension.html
intellijPlatform {
    pluginConfiguration {
        name = providers.gradleProperty("pluginName")
        version = providers.gradleProperty("pluginVersion")

        // Extract the <!-- Plugin description --> section from README.md and provide for the
        // plugin's manifest
        description =
            providers.fileContents(layout.projectDirectory.file("README.md")).asText.map {
                val start = "<!-- Plugin description -->"
                val end = "<!-- Plugin description end -->"

                with(it.lines()) {
                    if (!containsAll(listOf(start, end))) {
                        throw GradleException(
                            "Plugin description section not found in README.md:\n$start ... $end",
                        )
                    }
                    subList(indexOf(start) + 1, indexOf(end))
                        .joinToString("\n")
                        .let(::markdownToHTML)
                }
            }

        val changelog = project.changelog // local variable for configuration cache compatibility
        // Get the latest available change notes from the changelog file
        changeNotes =
            providers.gradleProperty("pluginVersion").map { pluginVersion ->
                with(changelog) {
                    renderItem(
                        (getOrNull(pluginVersion) ?: getUnreleased())
                            .withHeader(false)
                            .withEmptySections(false),
                        Changelog.OutputType.HTML,
                    )
                }
            }

        ideaVersion { sinceBuild = providers.gradleProperty("pluginSinceBuild") }
    }

    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }

    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
        // The pluginVersion is based on the SemVer (https://semver.org) and supports pre-release
        // labels, like 2.1.7-alpha.3
        // Specify pre-release label to publish the plugin in a custom Release Channel
        // automatically. Read more:
        // https://plugins.jetbrains.com/docs/intellij/publishing-plugin.html#specifying-a-release-channel
        channels =
            providers.gradleProperty("pluginVersion").map {
                listOf(it.substringAfter('-', "").substringBefore('.').ifEmpty { "default" })
            }
    }

    pluginVerification { ides { recommended() } }
}

// Configure Gradle Changelog Plugin - read more:
// https://github.com/JetBrains/gradle-changelog-plugin
changelog {
    groups.empty()
    repositoryUrl = providers.gradleProperty("pluginRepositoryUrl")
    versionPrefix = ""
}

// Configure Gradle Kover Plugin - read more:
// https://kotlin.github.io/kotlinx-kover/gradle-plugin/#configuration-details
kover { reports { total { xml { onCheck = true } } } }

tasks {
    // Select root scripts explicitly so IDE sandboxes and caches are never scanned.
    listOf("ktfmtCheckScripts", "ktfmtFormatScripts").forEach { taskName ->
        named<KtfmtBaseTask>(taskName) {
            setSource(files("build.gradle.kts", "settings.gradle.kts"))
        }
    }

    // Export the actual Kotlin-built injections for the opt-in real-server Playwright gate.
    register<JavaExec>("exportBrowserContract") {
        dependsOn(testClasses)
        classpath = sourceSets.test.get().runtimeClasspath + sourceSets.test.get().compileClasspath
        mainClass = "de.moritzf.opencodewebpanel.browser.OpenCodeBrowserContractExport"
        args(
            providers.gradleProperty("browserContractDirectory").getOrElse("/ocwp-contract"),
            providers.gradleProperty("browserContractOrigin").getOrElse("http://127.0.0.1:4096"),
            layout.buildDirectory.file("browser-contract/snippets.json").get().asFile.absolutePath,
        )
    }

    wrapper { gradleVersion = providers.gradleProperty("gradleVersion").get() }

    register<JavaExec>("checkSbxContract") {
        dependsOn(testClasses)
        classpath = sourceSets.test.get().runtimeClasspath + sourceSets.test.get().compileClasspath
        mainClass = "de.moritzf.opencodewebpanel.server.SbxContractCheck"
        args(
            providers.gradleProperty("sbxExecutable").getOrElse("sbx"),
            providers.gradleProperty("sbxLive").getOrElse("false"),
            layout.buildDirectory.dir("sbx-contract").get().asFile.absolutePath,
        )
    }

    publishPlugin { dependsOn(patchChangelog) }

    if (providers.gradleProperty("jcef").isPresent) {
        named<PrepareSandboxTask>("prepareTestSandbox") {
            // Station requests test-only IDE services absent from the bundled plugin.
            disabledPlugins.add("com.jetbrains.station")
        }
    }

    // Headful Chromium tests (JetBrains JBCefTestHelper pattern). Exclude their classes entirely
    // from normal `check`; the opt-in run executes only this suite in its own test process.
    // Run with: rtk ./gradlew test -Pjcef
    test {
        // Gradle flattens IDE module loaders. Prefer the platform's patched SVG library over
        // the incompatible charts copy when console inlays and other IDE controls render icons.
        classpath =
            files(
                classpath.filter { it.name == "module-intellij.libraries.jsvg.jar" },
                classpath,
            )
        val jcef = providers.gradleProperty("jcef").isPresent
        val sandboxJcef = jcef && providers.gradleProperty("sbxJcef").isPresent
        if (!jcef || sandboxJcef) {
            // Fixture VMs and unit tests that exercise provisioning must never touch real stores.
            // Use a fresh root even when reusing the Gradle configuration cache.
            doFirst {
                val prefix = if (sandboxJcef) "sbx-xdg-" else "sbx-"
                val home = Files.createTempDirectory(temporaryDir.toPath(), prefix).toRealPath()
                environment("OCWP_DATA_DIR", home.resolve("panel-data").toString())
                environment("OCWP_CONFIG_DIR", home.resolve("panel-config").toString())
                if (sandboxJcef) {
                    environment("XDG_CONFIG_HOME", home.toString())
                    systemProperty("openCode.sbxFixtureHome", home.toString())
                }
            }
        }
        if (jcef) {
            include("**/jcef/**")
            // Surface the fixtures' structural timeout diagnostics in the CI job log.
            testLogging.exceptionFormat = TestExceptionFormat.FULL
            // Track CLI changes when switching compatibility lanes in the same checkout.
            providers.environmentVariable("OPENCODE_JCEF_EXECUTABLE").orNull?.let {
                environment("OPENCODE_JCEF_EXECUTABLE", it)
            }
            systemProperty("java.awt.headless", "false")
            // Since 263, implicit test-mode trust overrides even an explicit project revocation.
            systemProperty("idea.trust.headless.disabled", "false")
            systemProperty("ide.browser.jcef.testMode.enabled", "true")
            systemProperty("openCode.jcefTests", "true")
            if (sandboxJcef) {
                systemProperty("openCode.sbxJcefTests", "true")
            }
        } else {
            exclude("**/jcef/**")
        }
    }
}
