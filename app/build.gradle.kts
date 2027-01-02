import groovy.json.JsonOutput
import java.net.URI

plugins {
    id("com.android.application")
}

// The optional public URL is visible in the APK. Only supply a public base, or an empty string for an offline build.
val projectCatalog = "https://github.com/ALEZOEX/burya/releases/download/book-001/"
val catalogBase = providers.gradleProperty("buryaCatalogBase").getOrElse(projectCatalog)
if (catalogBase.isNotEmpty()) {
    val url = runCatching { URI(catalogBase) }.getOrNull()
    require(url != null && url.scheme == "https" && url.host != null && url.userInfo == null &&
        url.query == null && url.fragment == null && url.rawPath.endsWith("/") &&
        url.normalize() == url && catalogBase.length <= 2048 &&
        (url.port == -1 || url.port in 1..65535)) {
        "buryaCatalogBase должен быть публичным адресом https://…/ без логина, запроса и фрагмента."
    }
}

// Embedding is opt-in. Never take the working directory or a legacy media catalog as assets.
val readerDirectory = providers.gradleProperty("readerDir")
if (readerDirectory.isPresent) {
    val directory = rootProject.file(readerDirectory.get())
    val verifyReader by tasks.registering(Exec::class) {
        commandLine("python3", rootProject.file("scripts/reader.py"), "verify", directory)
    }
    tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(verifyReader) }
}

android {
    namespace = "dev.alezoex.burya"
    compileSdk = 36
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    defaultConfig {
        buildConfigField("String", "PROJECT_CATALOG", JsonOutput.toJson(projectCatalog))
        buildConfigField("String", "CATALOG_BASE", JsonOutput.toJson(catalogBase))
        applicationId = "dev.alezoex.burya"
        minSdk = 26
        targetSdk = 36
        versionCode = project.providers.gradleProperty("buryaVersionCode").getOrElse("4").toInt()
        versionName = "0.${versionCode}"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    if (readerDirectory.isPresent) {
        sourceSets["main"].assets.directories.add(rootProject.file(readerDirectory.get()).absolutePath)
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    testImplementation("junit:junit:4.13.2")
}
