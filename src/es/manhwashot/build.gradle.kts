import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "ManhwaShot"
    versionCode = 5
    contentWarning = ContentWarning.MIXED

    source {
        lang = "es"
        baseUrl = "https://manhwashox.org"
    }

    deeplink {
        host("manhwashox.org")
        host("www.manhwashox.org")
        path("/manga/..*")
        path("/genero/..*")
        path("/explorar/.*")
    }
}
