FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src ./src
RUN mvn -q -B -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /srv
COPY --from=build /src/target/care-gap-service-1.0.0.jar app.jar
COPY data ./data
RUN useradd -m app && chown -R app /srv
USER app
EXPOSE 8080
HEALTHCHECK CMD wget -qO- http://localhost:${PORT:-8080}/healthz || exit 1
ENTRYPOINT ["java","-jar","app.jar"]
