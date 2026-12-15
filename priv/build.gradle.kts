// 特权来源的约定（IPrivHelper AIDL、PrivilegeSource 接口）和 helper 本体（在 root / Shizuku 起的进程里执行命令）。
// 不依赖任何具体来源的库：Shizuku、libsu 只出现在各自的模块里。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "dev.antty.priv"
    compileSdk = 35
    defaultConfig { minSdk = 29 }
    buildFeatures { aidl = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation(libs.coroutines.android)
    testImplementation(libs.junit)
}
