import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "玖生库"
    versionCode = 1
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        name = "玖生库"
        lang = "zh"
        baseUrl = "https://jiushengku.com"
    }
}
