import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.tasks.PrepareSandboxTask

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
        // JCEF moved into a bundled plugin in 2026.x (webview hosting, Phase 5).
        bundledPlugin("com.intellij.modules.jcef")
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

val repoRoot: String = layout.projectDirectory.asFile.parentFile.absolutePath

// Phase 7: the self-contained bridge folder (`npm run package:bridge` → dist/bridge-pkg) ships as a plain directory
// <plugin dir>/bridge/ next to lib/ (Node needs real files, not jar entries). BridgeLocator finds it at
// <plugin dir>/bridge/dist/bridge.js. Every sandbox (runIde, tests, buildPlugin's zip) gets the same copy.
val bridgePkgDir = file("$repoRoot/dist/bridge-pkg")
val bridgePkgCheck = file("$repoRoot/dist/bridge-pkg/dist/bridge.js")
tasks.withType<PrepareSandboxTask>().configureEach {
    inputs.files(fileTree(bridgePkgDir)).withPropertyName("bridgePkg")
    val check = bridgePkgCheck // a local, so the action does not capture the script object (configuration cache)
    doFirst {
        if (!check.isFile) {
            throw GradleException(
                "Packaged bridge not found ($check). Build it first in the repo root: `npm run package:bridge`.",
            )
        }
    }
    from(bridgePkgDir) {
        into(pluginName.map { "$it/bridge" })
        exclude("**/.DS_Store")
        filePermissions { unix("rw-r--r--") }
        dirPermissions { unix("rwxr-xr-x") }
    }
}

// Phase 5: the upstream webview bundles (webpack's webviewConfig → dist/webview), codicons, the page assets and
// the JCEF shim are copied into the plugin resources under /webview/ (served by dev.jbport.robothub.webview).
val webviewResourcesDir = layout.buildDirectory.dir("generated/webview-resources")
val copyWebviewAssets by tasks.registering(Sync::class) {
    description = "Copies dist/webview, dist/codicons, page assets and webview-shim/ into the plugin resources."
    val distWebview = file("$repoRoot/dist/webview")
    val bundleCheck = file("$repoRoot/dist/webview/BlocklypyWebview.js")
    inputs.files(fileTree(distWebview))
    doFirst {
        if (!bundleCheck.isFile) {
            throw GradleException(
                "Webview bundles not found in $distWebview. Build them first in the repo root: " +
                    "`npm run compile` (or `npx webpack --config webpack.config.js`).",
            )
        }
    }
    into(webviewResourcesDir.map { it.dir("webview") })
    from("$repoRoot/dist/webview") {
        into("dist/webview")
        exclude("**/*.map")
    }
    from("$repoRoot/dist/codicons") { into("dist/codicons") }
    from("$repoRoot/asset") {
        into("asset")
        include("icons/logo-small-spin.svg", "template-robot-sizing.jpg")
    }
    from("$repoRoot/webview-shim") {
        into("shim")
        include("vscode-api-shim.js", "default-styles.css")
    }
}
sourceSets.main {
    resources.srcDir(webviewResourcesDir)
}

tasks {
    processResources {
        dependsOn(copyWebviewAssets)
    }
    runIde {
        // runIde uses the packaged bridge in the sandbox like an installed plugin. `./gradlew runIde -PdevBridge`
        // uses the repo's dist/bridge.js instead (`npm run build:bridge` only, no package:bridge round trip).
        if (providers.gradleProperty("devBridge").isPresent) {
            systemProperty("jbport.bridge.js", "$repoRoot/dist/bridge.js")
        }
        systemProperty("jbport.webview.test", "true")
        systemProperty("jbport.webview.testPanel", "true")
    }
    test {
        systemProperty("jbport.repo.root", repoRoot)
        // Opt-in pip helper test against a real venv: ./gradlew test -Djbport.pipTest.venv=/path/to/venv
        providers.systemProperty("jbport.pipTest.venv").orNull?.let { systemProperty("jbport.pipTest.venv", it) }
    }
}
