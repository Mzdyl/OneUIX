package io.github.soclear.oneuix.ui.category

import io.github.soclear.oneuix.common.Package

enum class Category(val packageName: String) {
    Android(Package.ANDROID),
    SystemUI(Package.SYSTEMUI),
    Settings(Package.SETTINGS),
    Call(Package.DIALER),
    Camera(Package.CAMERA),
    Bixby(Package.BIXBY_AGENT),
    Browser(Package.BROWSER),
    Calendar(Package.CALENDAR),
    DualApp(Package.DUAL_APP),
    Email(Package.EMAIL),
    Gallery(Package.GALLERY),
    GalaxyStore(Package.STORE),
    Health(Package.HEALTH),
    HealthMonitor(Package.HEALTH_MONITOR),
    SmartSuggestions(Package.SMART_SUGGESTIONS),
    Launcher(Package.LAUNCHER),
    Messaging(Package.MESSAGING),
    MyFiles(Package.MY_FILES),
    NFC(Package.NFC),
    Notes(Package.NOTES),
    PhotoRetouching(Package.PHOTO_RETOUCHING),
    SketchBook(Package.SKETCH_BOOK),
    SPen(Package.TRANSLATION),
    ThemeCenter(Package.THEME_CENTER),
    ThemeStore(Package.THEME_STORE),
    Video(Package.VIDEO),
    WatchManager(Package.WATCH_MANAGER),
    Weather(Package.WEATHER),
    QuickShare(Package.SHARE_LIVE),
    Other("");
}
