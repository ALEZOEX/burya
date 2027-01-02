import groovy.json.JsonSlurper
import groovy.json.JsonOutput
import java.net.URI

plugins {
    id("com.android.application")
}

// The optional public URL is visible in the APK. Private sources are entered on the device.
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

val customBook = providers.gradleProperty("bookDir")
val bookAssets = rootProject.layout.projectDirectory.dir(customBook.getOrElse("out/book"))
val embedDebugBook = customBook.isPresent

val verifyBook by tasks.registering {
    val directory = bookAssets.asFile
    val index = directory.resolve("book.json")
    doLast {
        check(index.isFile) {
            "Отсутствует $index. Перед сборкой подготовьте книгу по инструкции в README.md."
        }
        val book = JsonSlurper().parse(index, "UTF-8") as Map<*, *>
        val chapters = book["chapters"] as? List<*>
        check(!chapters.isNullOrEmpty()) { "В $index нет глав" }
        chapters.forEachIndexed { index, chapter ->
            check((chapter as? Map<*, *>)?.get("number") == index + 1) {
                "Пронумеруйте главы по порядку, начиная с 1."
            }
            val text = directory.resolve((index + 1).toString().padStart(3, '0') + ".txt")
            check(text.isFile && text.length() > 0) {
                "Отсутствует или пуст текст главы: $text. Подготовьте книгу по инструкции в README.md."
            }
        }
    }
}

if (embedDebugBook) {
    tasks.matching { it.name == "preDebugBuild" }.configureEach { dependsOn(verifyBook) }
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
        versionCode = project.providers.gradleProperty("buryaVersionCode").getOrElse("1").toInt()
        versionName = "0.${versionCode}"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // A release must be safe to distribute even on a workstation with a personal book.
    if (embedDebugBook) sourceSets["debug"].assets.directories.add(bookAssets.asFile.absolutePath)
    androidResources { noCompress += "wav" }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
}

dependencies {
    val media3 = "1.11.1"
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-session:$media3")
    testImplementation("junit:junit:4.13.2")
}
