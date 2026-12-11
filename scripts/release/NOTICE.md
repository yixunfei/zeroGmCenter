# GM Web 第三方组件资料

`frontend.cdx.json` 记录前端构建安装的依赖，包含构建和测试工具。`backend.cdx.json` 记录 Maven 编译及运行依赖。`third-party-licenses.zip` 收录已安装 npm 包根目录提供的许可和声明，以及 Spring Boot JAR 中各依赖自带的许可和声明。

运行镜像保留基础系统的 `/usr/share/doc` 和 Temurin 的 `/opt/java/openjdk/legal`。MySQL、Redis、对象存储和用于部署的外部组件按部署选定的版本单独列出。

商业再分发前，以交付的实际版本核验完整许可义务和授权，特别是数据库驱动、内嵌的传递依赖、基础镜像和外部服务。SBOM 中的许可字段和随附原文用于核验。
