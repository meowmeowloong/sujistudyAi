# 速吉学习后端镜像：JRE 17 加 ffmpeg 与 tesseract 中文语言包。
# 构建上下文是 server 目录，先执行 scripts/verify.sh 或 mvn verify 产出 target 下的 jar。
FROM eclipse-temurin:17-jre-jammy

# ffmpeg 用于视频抽帧与音频转码，tesseract 用于真题与关键帧文字识别，curl 供健康检查使用。
RUN apt-get update \
 && apt-get install -y --no-install-recommends \
      ffmpeg tesseract-ocr tesseract-ocr-chi-sim tesseract-ocr-eng \
      tzdata curl \
 && rm -rf /var/lib/apt/lists/*

# 临时目录指到磁盘上的固定位置，抽帧与转码产物不落进容器可写层。
ENV TZ=Asia/Shanghai \
    LANG=C.UTF-8 \
    JAVA_TOOL_OPTIONS="-Xms192m -Xmx384m -XX:MaxMetaspaceSize=128m -XX:+UseSerialGC -Xss512k -Djava.io.tmpdir=/var/tmp/sujistudy"

RUN groupadd -g 10001 sujistudy \
 && useradd -u 10001 -g sujistudy -s /usr/sbin/nologin sujistudy \
 && mkdir -p /app /var/tmp/sujistudy \
 && chown -R sujistudy:sujistudy /app /var/tmp/sujistudy

WORKDIR /app
COPY --chown=sujistudy:sujistudy target/*.jar app.jar

USER sujistudy
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
