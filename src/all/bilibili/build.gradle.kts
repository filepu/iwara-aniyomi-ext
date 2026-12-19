import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Bilibili"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        name = "哔哩哔哩"
        lang = "zh"
        baseUrl = "https://www.bilibili.com"
    }
}
