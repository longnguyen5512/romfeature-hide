buildscript {
    dependencies {
        // AGP 9 has built-in Kotlin; putting a newer KGP on the classpath overrides the one it bundles.
        classpath(libs.kotlin.gradle.plugin)
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
}
