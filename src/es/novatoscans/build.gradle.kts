plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Novato Scans"
    versionCode = 2
    contentWarning = ContentWarning.SAFE
    libVersion = "1.4"
    theme = "zeistmanga"

    source {
        lang = "es"
        baseUrl = "https://novatoscans.blogspot.com"
    }
}
