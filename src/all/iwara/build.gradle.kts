import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Iwara"
    versionCode = 12
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        lang = "all"
        baseUrl = "https://www.iwara.tv"
    }
}

dependencies {
    implementation(project(":lib:cloudflareinterceptor"))
}
