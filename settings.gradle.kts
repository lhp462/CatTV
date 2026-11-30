pluginManagement {
  repositories {
    if (System.getenv("CI") != null) {
      google()
      mavenCentral()
      gradlePluginPortal()
    } else {
      // Mirrors (helpful in regions where dl.google.com is unreliable)
      maven("https://maven.aliyun.com/repository/google")
      maven("https://maven.aliyun.com/repository/gradle-plugin")
      maven("https://maven.aliyun.com/repository/public")
      google()
      mavenCentral()
      gradlePluginPortal()
    }
  }
}

dependencyResolutionManagement {
  repositories {
    if (System.getenv("CI") != null) {
      google()
      mavenCentral()
    } else {
      maven("https://maven.aliyun.com/repository/google")
      maven("https://maven.aliyun.com/repository/public")
      google()
      mavenCentral()
    }
  }
}

rootProject.name = "CatTV-mobile"

include(":shared")
include(":androidApp")
