// root 特权来源：libsu 的 RootService 在 su 下起一个 app_process，跑 :priv 里的 helper。
// 只有这个模块 import com.topjohnwu.superuser；App 经 ServiceLoader 找到 RootSource.Factory。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "dev.antty.priv.root"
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
    implementation(libs.libsu.core)
    implementation(libs.libsu.service)
}
