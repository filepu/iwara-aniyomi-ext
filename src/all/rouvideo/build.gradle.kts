import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "RouVideo"
    versionCode = 17
    contentWarning = ContentWarning.NSFW
    libVersion = "14"

    listOf("all", "zh", "en", "vi").forEach {
        source {
            name = "肉視頻"
            lang = it
            baseUrl = "https://rou.video"
        }
    }

    deeplink {
        host("rou.video")
        path("/t/.*")
        path("/v/.*")
    }
}
