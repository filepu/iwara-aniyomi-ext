import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "BepisDB"
    versionCode = 1
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        name = "BepisDB Koikatsu"
        lang = "en"
        baseUrl = "https://db.bepis.moe"
    }
}
