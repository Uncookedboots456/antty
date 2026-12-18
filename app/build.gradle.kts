plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

android {
    // 包名是占位：上架或发布前按你的域名 / GitHub 用户名改掉（applicationId 一旦发布就不能再改）
    namespace = "dev.antty"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.antty"
        minSdk = 29
        // 可以高于 28：所有可执行文件都放在 jniLibs，安装时解到 nativeLibraryDir 执行，不碰数据目录的 W^X 限制
        targetSdk = 35
        versionCode = 2
        versionName = "0.1.1"
        ndk { abiFilters += "arm64-v8a" }
    }

    // proot、载入器和 antty 命令都要从 nativeLibraryDir 直接执行，安装时必须解压到磁盘
    packaging {
        jniLibs { useLegacyPackaging = true }
    }

    // assets/runtime/rootfs.tar.xz 已经是 xz，不要再压一遍
    androidResources {
        noCompress += "xz"
        generateLocaleConfig = true
    }

    buildTypes {
        debug { isPseudoLocalesEnabled = true }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

// 新终端引擎（Rust + libghostty-vt，见 CLAUDE.md「终端引擎」）：tools/terminal/build-engine.sh 编成 libantty_engine.so
// 和 libantty_host.so（桥接在宿主上起命令，特权 helper 也加载），
// 输出到 build 目录再并进 jniLibs，不进仓库。第一次要下载 Zig 和 libghostty-vt 并编译，要几分钟。
val engineJniLibs = layout.buildDirectory.dir("engine/jniLibs")
val buildEngine = tasks.register<Exec>("buildEngine") {
    group = "build"
    description = "编译新终端引擎 libantty_engine.so 和 libantty_host.so"
    val root = rootProject.projectDir
    inputs.dir(root.resolve("native/crates"))
    inputs.files(
        root.resolve("native/Cargo.toml"),
        root.resolve("native/Cargo.lock"),
        root.resolve("native/rust-toolchain.toml"),
        root.resolve("tools/terminal/libghostty.lock"),
        root.resolve("tools/terminal/build-libghostty.sh"),
        root.resolve("tools/terminal/build-engine.sh"),
    )
    outputs.dir(engineJniLibs)
    commandLine(root.resolve("tools/terminal/build-engine.sh").absolutePath, engineJniLibs.get().asFile.absolutePath)
}
android.sourceSets["main"].jniLibs.srcDir(engineJniLibs)
tasks.named("preBuild") { dependsOn(buildEngine) }

dependencies {
    // 特权来源：App 只认 :priv 里的接口；来源模块只在运行时出现（ServiceLoader），App 的代码引用不到它们
    implementation(project(":priv"))
    runtimeOnly(project(":priv-root"))
    runtimeOnly(project(":priv-shizuku"))
    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)
    implementation(libs.commons.compress)
    implementation(libs.xz)
    implementation(libs.termux.terminal.view)
    implementation(libs.termux.terminal.emulator)
    testImplementation(libs.junit)
}
