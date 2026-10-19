FROM eclipse-temurin:8-jre

WORKDIR /app

# 时区必须钉死：容器默认 UTC，代码里有 LocalDateTime.now()，
# 一旦和 DB 差 8 小时，"刚下的单被判超时取消"那个 Bug 会原样复发
ENV TZ=Asia/Shanghai

# 不写死版本号：mvn 产物名带 version，写死会在改版本那天静默失败
COPY target/*.jar app.jar

EXPOSE 8081

# JDK8 不认 -XX:MaxRAMPercentage=75（报 Improperly specified VM option），
# 而且没给容器设内存上限时它本来就无效。直接给固定堆更适合这台 6G 的 VM：
# 剩下留给 MySQL / Redis / Kafka。
ENTRYPOINT ["java", "-Xmx1g", "-Duser.timezone=Asia/Shanghai", "-jar", "/app/app.jar"]
