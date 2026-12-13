import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "HuangGuo"
    versionCode = 3
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        name = "黄果短剧"
        lang = "zh"
        baseUrl = "https://huangguoai.com"
    }
}

dependencies {
    implementation(project(":lib:imgserver"))
}
