# City Hospital Billing. Builds itself: only Docker is needed.
FROM maven:3.9.11-eclipse-temurin-25 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -B -ntp -q dependency:go-offline
COPY src src
RUN mvn -B -ntp -q package -DskipTests

FROM eclipse-temurin:25-jre
RUN groupadd -r billing && useradd -r -g billing -u 10001 billing && mkdir /data && chown billing:billing /data
COPY --from=build /src/target/hospital-billing.jar /app/app.jar
USER billing
ENV BILLING_DATA_DIR=/data
EXPOSE 8095
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
