import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "ZodGame"
    versionCode = 12
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        name = "ZodGame"
        lang = "zh"
        baseUrl = "https://zodgame.xyz"
    }
}

dependencies {
    implementation(project(":lib:imgserver"))
}
