import com.android.build.api.variant.HostTestBuilder
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}
android {
    namespace = "com.coursekeeper"
    compileSdk { version = release(37) }
    defaultConfig {
        applicationId = "com.coursekeeper"
        minSdk = 26
        targetSdk = 37
        versionCode = 2
        versionName = "0.2.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }
    sourceSets.getByName("test").resources.directories.add("schemas")

    // release 签名：密钥库不入库。参数来自环境变量（CI）或 local.properties 的 keystore.*（本机，
    // 属性文件里路径写正斜杠，口令只用 ASCII），两项都不配置时产出 app-release-unsigned.apk，
    // 只允许用于本机验证，不可对外分发；只配一部分则直接报错，避免拼出半套配置。
    val signingProps = Properties().apply {
        val file = rootProject.file("local.properties")
        if (file.exists()) file.inputStream().use { load(it) }
    }
    fun signingValue(envName: String, propKey: String): String? =
        (System.getenv("COURSEKEEPER_$envName") ?: signingProps.getProperty("keystore.$propKey"))
            ?.takeIf { it.isNotBlank() }
    val keystorePath = signingValue("KEYSTORE_PATH", "filePath")
    val storePassword = signingValue("KEYSTORE_PASSWORD", "password")
    val keyAlias = signingValue("KEY_ALIAS", "keyAlias")
    val keyPassword = signingValue("KEY_PASSWORD", "keyPassword")
    val missingSigning = listOf(
        "keystore.filePath / COURSEKEEPER_KEYSTORE_PATH" to keystorePath,
        "keystore.password / COURSEKEEPER_KEYSTORE_PASSWORD" to storePassword,
        "keystore.keyAlias / COURSEKEEPER_KEY_ALIAS" to keyAlias,
        "keystore.keyPassword / COURSEKEEPER_KEY_PASSWORD" to keyPassword,
    ).filter { it.second == null }.map { it.first }
    when {
        keystorePath == null && missingSigning.size == 4 ->
            logger.warn("COURSEKEEPER: 未配置 release 密钥库，产出 app-release-unsigned.apk（不签名，不可对外分发）")
        missingSigning.isNotEmpty() ->
            throw GradleException("COURSEKEEPER: release 签名配置不完整，缺少：${missingSigning.joinToString("、")}")
        else -> signingConfigs.create("release") {
            storeFile = file(keystorePath!!)
            this.storePassword = storePassword
            this.keyAlias = keyAlias
            this.keyPassword = keyPassword
        }
    }
    buildTypes {
        release {
            // 混淆需另配 Room/Compose 的 keep 规则并真机验证，本期先不开。
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.findByName("release")
        }
    }
}
// release 变体默认不建单测任务；CI 在 main 上用 testReleaseUnitTest 做门禁。
androidComponents {
    beforeVariants(selector().withBuildType("release")) {
        it.hostTests[HostTestBuilder.UNIT_TEST_TYPE]?.enable = true
    }
}
ksp { arg("room.schemaLocation", "$projectDir/schemas") }

tasks.withType<Test>().configureEach {
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

dependencies {
    implementation("androidx.room:room-runtime:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")
    implementation("androidx.datastore:datastore-preferences:1.3.0")
    implementation(platform("androidx.compose:compose-bom:2026.02.01"))
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    debugImplementation("androidx.compose.ui:ui-tooling")
    // BYOK 模型网络层（F，A01 §二）：独立 OkHttpClient，仅 https，不共用教务 WebView CookieJar。
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    // org.json 在 android.jar 有桩类，JVM 单测用完整实现保证解析行为一致。
    testImplementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation("androidx.test:core:1.7.0")
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.02.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    // C 的 R08/R12 真机验收：设备内 MockWebServer 以临时证书走真实 HTTPS/JSON，
    // 不落盘、不提交任何私钥，也不改生产/debug 的信任配置。
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    // Compose's transitive Espresso 3.5.0 uses InputManager reflection removed in API 37.
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
