FROM eclipse-temurin:23-jdk AS build

WORKDIR /workspace
COPY gradlew build.gradle settings.gradle ./
COPY gradle/ gradle/
COPY src/main/ src/main/
RUN ./gradlew --no-daemon bootJar

FROM eclipse-temurin:23-jre

WORKDIR /app
COPY --from=build /workspace/build/libs/mercadinho-0.0.1-SNAPSHOT.jar /app/mercadinho.jar
ENV JAVA_TOOL_OPTIONS="-Xms64m -Xmx128m"
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["sh", "-c", "exec java -jar /app/mercadinho.jar --server.address=0.0.0.0 --server.port=\"${PORT:-8080}\""]
