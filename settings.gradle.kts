pluginManagement {
    repositories {
        google()
        // 阿里云公共镜像：中国大陆网络下访问 Maven Central 可能握不上 SSL / 很慢。
        // 放在官方源前面，海外用户也能访问；不需要的话删掉这一行即可。
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        mavenCentral()
    }
}

rootProject.name = "MobileAgent"
include(":app")
