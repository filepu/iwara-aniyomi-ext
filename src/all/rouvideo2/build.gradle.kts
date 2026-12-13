import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "RouVideo2"
    versionCode = 30
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        name = "肉視頻"
        lang = "all"
        baseUrl = "https://rou.video"
    }
}

dependencies {
    implementation(project(":lib:m3u8server"))
}
