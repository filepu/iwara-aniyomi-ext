import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "JiuShengKu"
    versionCode = 2
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        name = "玖生库"
        lang = "zh"
        baseUrl = "https://jiushengku.com"
    }
}

dependencies {
    implementation(project(":lib:imgserver"))
}
