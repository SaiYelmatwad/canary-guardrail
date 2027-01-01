FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
COPY core core
COPY app app
COPY lambda lambda
RUN mvn -B -q -DskipTests package dependency:copy-dependencies -DincludeScope=runtime

# Used by deploy.sh to export the Lambda jar to the host
FROM scratch AS jar
COPY --from=build /src/lambda/target/evaluator.jar /evaluator.jar

FROM eclipse-temurin:21-jre AS evaluator
COPY --from=build /src/core/target/core-1.0.jar /opt/lib/
COPY --from=build /src/core/target/dependency/ /opt/lib/
ENTRYPOINT ["java", "-cp", "/opt/lib/*", "guard.core.LocalEvaluator"]

FROM eclipse-temurin:21-jre AS app
COPY --from=build /src/app/target/app.jar /app.jar
USER 10001
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=70", "-jar", "/app.jar"]
