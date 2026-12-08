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
