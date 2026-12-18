// Shizuku 特权来源：Shizuku 的 UserService 以 shell（adb 启动）或 root 起一个 app_process，跑 :priv 里的 helper。
// 只有这个模块 import rikka.shizuku；App 经 ServiceLoader 找到 ShizukuSource.Factory，去掉这个模块 App 照样能编、能跑。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "dev.antty.priv.shizuku"
    compileSdk = 35
    defaultConfig { minSdk = 29 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation(project(":priv"))
    implementation(libs.coroutines.android)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    testImplementation(libs.junit)
}
