import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "SouthPlus"
    versionCode = 10
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        name = "南+"
        lang = "zh"
        baseUrl = "https://www.south-plus.net"
    }
}

dependencies {
    implementation(project(":lib:imgserver"))
}
