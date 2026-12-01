plugins {
    kotlin("jvm")
    `java-library`
    `maven-publish`
}

kotlin {
    // Android (ART) でも動くように Java 17 のバイトコードにする
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        // CI の lint では -Pwerror を付けて警告をエラーにする
        allWarningsAsErrors.set(providers.gradleProperty("werror").isPresent)
    }
    explicitApi()
}

// jar の名前を Maven の artifactId と揃える (GitHub のリリースに添付して ivy リポジトリとして取れるように)
base {
    archivesName.set("kompressor-zstd")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}

dependencies {
    testImplementation(kotlin("test"))
    // テストで参照実装 (libzstd) の圧縮結果と比べる。ライブラリ本体は依存しない
    testImplementation(libs.zstd.jni)
}

tasks.withType<Jar>().configureEach {
    from(rootProject.files("LICENSE")) { into("META-INF") }
}

tasks.test {
    useJUnitPlatform()
    maxHeapSize = "2g"
    providers.gradleProperty("kompressor.fuzzScale").orNull?.let { systemProperty("kompressor.fuzzScale", it) }
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            artifactId = "kompressor-zstd"
            from(components["java"])
        }
    }
}
