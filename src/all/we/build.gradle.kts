import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "WallpaperEngine"
    versionCode = 4
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        name = "小红车工坊"
        lang = "zh"
        baseUrl = "https://steamcommunity.com"
    }
}
