import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "MoeFantasy"
    versionCode = 17
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        name = "萌幻之乡"
        lang = "zh"
        baseUrl = "https://www.mhh1.com"
    }
}
