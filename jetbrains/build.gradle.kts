import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.5.0"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = providers.gradleProperty("pluginGroup").get()
version = providers.gradleProperty("pluginVersion").get()

kotlin {
    jvmToolchain(21)
    compilerOptions {
        // No compiler-generated overrides of platform interface defaults (verifyPlugin reports them as deprecated/experimental usages).
        jvmDefault.set(org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.NO_COMPATIBILITY)
    }
}

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

val localIde: String? = providers.gradleProperty("localIde").orNull
    ?: listOf("${System.getProperty("user.home")}/Applications/PyCharm.app", "/Applications/PyCharm.app")
        .firstOrNull { file(it).exists() }

dependencies {
    intellijPlatform {
        if (localIde != null) local(localIde) else pycharm(providers.gradleProperty("platformVersion"))
        bundledPlugin("PythonCore")
        testFramework(TestFrameworkType.Platform)
    }
    testImplementation("junit:junit:4.13.2")
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "263"
        }
    }
}

// Phase 2: until the bridge is packaged (Phase 7), runIde and tests use the repo's dist/bridge.js
// (`npm run build:bridge` in the repo root).
val repoRoot: String = layout.projectDirectory.asFile.parentFile.absolutePath

tasks {
    runIde {
        systemProperty("jbport.bridge.js", "$repoRoot/dist/bridge.js")
    }
    test {
        systemProperty("jbport.repo.root", repoRoot)
    }
}
