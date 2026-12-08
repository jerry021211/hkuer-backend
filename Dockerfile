FROM eclipse-temurin:21-jdk-alpine

MAINTAINER Jerry

# 工作目录
WORKDIR /usr/local/java

# 这里的时区设置建议保留，alpine 镜像可能需要安装 tzdata，如果是 temurin 标准版通常自带
RUN ln -snf /usr/share/zoneinfo/$TZ /etc/localtime && echo $TZ > /etc/timezone

ENV TZ=Asia/Shanghai
EXPOSE 9091
ENV HKUER_LOCAL_CONFIG=/run/secrets/hkuer/application-local.properties

ARG JAR_FILE
ADD ${JAR_FILE} ./Hkuer.jar

ENTRYPOINT ["java", "-jar", "/usr/local/java/Hkuer.jar"]
