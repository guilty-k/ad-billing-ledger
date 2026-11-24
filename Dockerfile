# syntax=docker/dockerfile:1
# biller·collector 공용 이미지. 모듈은 빌드 인자로 고른다.
#   docker build --build-arg MODULE=biller -t ad-billing-ledger/biller .

# 1) 빌드: Gradle 캐시는 BuildKit 캐시 마운트에 두어 이미지에 남기지 않는다.
FROM eclipse-temurin:21-jdk AS build
ARG MODULE
WORKDIR /workspace
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
COPY contracts contracts
COPY biller/build.gradle.kts biller/build.gradle.kts
COPY collector/build.gradle.kts collector/build.gradle.kts
COPY ${MODULE} ${MODULE}
RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew --no-daemon :${MODULE}:bootJar -x test \
    && cp ${MODULE}/build/libs/${MODULE}-*[0-9].jar /workspace/app.jar

# 2) 계층 분리: 자주 바뀌는 애플리케이션 코드와 거의 안 바뀌는 의존성을 다른 레이어로 나눈다.
FROM eclipse-temurin:21-jre AS layers
WORKDIR /layers
COPY --from=build /workspace/app.jar app.jar
RUN java -Djarmode=tools -jar app.jar extract --layers --destination extracted

# 3) 실행: JRE만 든 Alpine 이미지, root가 아닌 사용자로.
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN adduser -S -u 10001 -H app
COPY --from=layers /layers/extracted/dependencies/ ./
COPY --from=layers /layers/extracted/spring-boot-loader/ ./
COPY --from=layers /layers/extracted/snapshot-dependencies/ ./
COPY --from=layers /layers/extracted/application/ ./
USER 10001
# 컨테이너 메모리 한도의 75%까지 힙으로 쓰고, OOM이면 죽어서 오케스트레이터가 다시 띄우게 한다.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["java", "-jar", "app.jar"]
