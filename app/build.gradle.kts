plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.fix.romfeatures"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "com.fix.romfeatures"
        minSdk = 26
        targetSdk = 37
        val versionMajor = 2
        val versionMinor = 0
        val versionPatch = 1
        val buildNumber = 0
        versionCode = versionMajor * 10000 + versionMinor * 100 + versionPatch * 10 + buildNumber
        versionName = "$versionMajor.$versionMinor.$versionPatch"
    }

    // Keep signing with the repo-local keystore so the APK stays upgradeable in
    // place over the one built by the old build.sh. Falls back to the default
    // ~/.android/debug.keystore when the file is absent (it is git-ignored).
    signingConfigs {
        val ks = rootProject.file("debug.keystore")
        if (ks.exists()) {
            getByName("debug") {
                storeFile = ks
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            // Needs minify. Shrinks unused resources; the xposed_scope array is kept
            // because the manifest references it.
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("debug")
            // Embed the git commit in META-INF/version-control-info.textproto so an
            // installed APK can be traced back to the source it was built from.
            // AGP reads .git/HEAD directly and fails the build when it is missing,
            // which is the case inside this repo's submodule checkout (there .git is
            // a file pointing at ../.git/modules/..), so only enable it when
            // the project root is a plain clone.
            vcsInfo.include = rootProject.file(".git/HEAD").exists()
        }
    }

    // Drop the dependency-metadata signing block (the module has no dependencies).
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        resources {
            // Kotlin stdlib metadata for reflection/IDE use; no runtime code needs it.
            excludes += setOf("kotlin/**", "META-INF/*.kotlin_module", "META-INF/*.version")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_25
        targetCompatibility = JavaVersion.VERSION_25
    }
}

kotlin {
    compilerOptions {
        // Skip the null-check intrinsics Kotlin adds to every public signature: the
        // hooks are called by the Xposed framework, so they only cost dex bytes.
        freeCompilerArgs.addAll(
            "-Xno-param-assertions",
            "-Xno-call-assertions",
            "-Xno-receiver-assertions",
        )
    }
}

dependencies {
    // Modern Xposed API: compile-time only, the framework (Vector/LSPosed) provides it.
    compileOnly(libs.libxposed.api)
    // Module-app side of the framework link (XposedProvider + XposedServiceHelper).
    implementation(libs.libxposed.service)
    // Hidden framework class the hook references; not in the public android.jar.
    compileOnly(project(":android-stubs"))
}

// ./gradlew exportApk -> <repo root>/RomFeatureHide.apk (committed, as before).
// A plain doLast copy rather than a Copy task: a Copy into the project root would
// declare the whole root (including build/) as its output and trip Gradle's
// implicit-dependency validation.
val exportApk = tasks.register("exportApk") {
    val apkDir = layout.buildDirectory.dir("outputs/apk/release")
    val target = rootProject.layout.projectDirectory.file("RomFeatureHide.apk").asFile
    dependsOn("assembleRelease")
    doLast {
        val apk = apkDir.get().asFile.listFiles { f -> f.extension == "apk" }!!.single()
        apk.copyTo(target, overwrite = true)
        println("Exported ${target.name} (${target.length()} bytes)")
    }
}
