import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AsmrOne"
    versionCode = 3
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        name = "ASMR.one"
        lang = "zh"
        baseUrl = "https://asmr.one"
    }
}
