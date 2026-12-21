import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "KKnow"
    versionCode = 1
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        name = "KKnow"
        lang = "en"
        baseUrl = "https://kknow.cc"
    }
}

dependencies {
    implementation(project(":lib:imgserver"))
}
