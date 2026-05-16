plugins {
    `java-gradle-plugin`
}

repositories {
    google()
    mavenCentral()
}

dependencies {
    compileOnly(libs.gradle.api)
    implementation(libs.asm)
}

gradlePlugin {
    plugins {
        create("modernApiCompat") {
            id = "org.lsposed.modern-api-compat"
            implementationClass = "org.lsposed.gradle.ModernApiCompatPlugin"
        }
    }
}
