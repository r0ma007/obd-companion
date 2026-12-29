plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
import java.util.Properties
val signingProps = Properties().apply {
    val f = rootProject.file("signing.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val hasStableSigning = signingProps.getProperty("storeFile") != null &&
    rootProject.file(signingProps.getProperty("storeFile")).exists()
android {
    namespace = "com.roman.obdcompanion"
    compileSdk = 36
    buildToolsVersion = "35.0.0"
    defaultConfig {
        applicationId = "com.roman.obdcompanion"
        minSdk = 26; targetSdk = 36
        versionCode = 31; versionName = "1.11.4"
    }
    signingConfigs {
        if (hasStableSigning) create("stable") {
            storeFile = rootProject.file(signingProps.getProperty("storeFile"))
            storePassword = signingProps.getProperty("storePassword")
            keyAlias = signingProps.getProperty("keyAlias")
            keyPassword = signingProps.getProperty("keyPassword")
        }
    }
    buildTypes {
        debug { if (hasStableSigning) signingConfig = signingConfigs.getByName("stable") }
        release { isMinifyEnabled = true; isShrinkResources = true; proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro"); if (hasStableSigning) signingConfig = signingConfigs.getByName("stable") }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    testOptions { unitTests { isIncludeAndroidResources = true } }
    kotlinOptions { jvmTarget = "17" }
}
configurations.all {
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib-jdk7")
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib-jdk8")
}
dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity:1.9.2")
    implementation("androidx.core:core:1.13.1")
    implementation("org.osmdroid:osmdroid-android:6.1.20")
    testImplementation("junit:junit:4.13.2")
    // Screen-render tests: draw real Activities to PNGs on the JVM so
    // the UI can be critiqued visually without a phone/emulator.
    testImplementation("org.robolectric:robolectric:4.14.1")
}
