import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Japscan Neo"
    versionCode = 2
    contentWarning = ContentWarning.SAFE

    source {
        lang = "fr"
        baseUrl = "http://localhost:8080"
    }
}
