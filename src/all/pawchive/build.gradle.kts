import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Pawchive"
    versionCode = 1
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        name = "Pawchive"
        lang = "en"
        baseUrl = "https://pawchive.pw"
    }
}
