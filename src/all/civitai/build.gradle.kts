import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Civitai"
    versionCode = 3
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        name = "Civitai 视频"
        lang = "zh"
        baseUrl = "https://civitai.red"
    }
}
