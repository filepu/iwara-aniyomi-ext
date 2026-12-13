import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Civitai"
    versionCode = 1
    contentWarning = ContentWarning.MIXED

    source {
        lang = "zh"
        name = "Civitai 图集"
        baseUrl = "https://civitai.red"
    }
}
