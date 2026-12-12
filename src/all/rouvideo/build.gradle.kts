import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "RouVideo"
    versionCode = 20
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        name = "肉視頻"
        lang = "all"
        baseUrl = "https://rou.video"
    }

    deeplink {
        host("rou.video")
        path("/t/.*")
        path("/v/.*")
    }
}

dependencies {
    implementation(project(":lib:m3u8server"))
}
