// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
}

buildscript {
    repositories {
        // As in settings.gradle.kts: the mirror first, for the build's own classpath.
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        mavenCentral()
    }
    dependencies {
        // AGP 9 compiles Kotlin itself, with the Kotlin Gradle plugin on this
        // classpath. The one it asks for, 2.2.10, cannot read libraries built
        // with 2.4; QuickJS, which runs the agent's plugins, is built with
        // 2.4. Named here, as the AGP documentation prescribes, AGP uses this one.
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
    }
}
