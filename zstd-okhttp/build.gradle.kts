plugins {
    kotlin("jvm")
    `java-library`
    `maven-publish`
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        allWarningsAsErrors.set(providers.gradleProperty("werror").isPresent)
    }
    explicitApi()
}

// jar の名前を Maven の artifactId と揃える (GitHub のリリースに添付して ivy リポジトリとして取れるように)
base {
    archivesName.set("kompressor-zstd-okhttp")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}

dependencies {
    api(project(":zstd"))
    // アプリが使う OkHttp の版を押し上げないように、CompressionInterceptor が入った最初の版に依存する
    api(libs.okhttp)

    testImplementation(kotlin("test"))
    testImplementation(libs.okhttp.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.zstd.jni)
}

tasks.withType<Jar>().configureEach {
    from(rootProject.files("LICENSE")) { into("META-INF") }
}

tasks.test {
    useJUnitPlatform()
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            artifactId = "kompressor-zstd-okhttp"
            from(components["java"])
        }
    }
}
