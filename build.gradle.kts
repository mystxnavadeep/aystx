buildscript {
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2")
        mavenCentral()
    }
    dependencies { classpath("com.android.tools.build:gradle:9.4.1"); classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.3.10") }
}
