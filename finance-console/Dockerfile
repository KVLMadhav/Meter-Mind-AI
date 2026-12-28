FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src src
RUN mvn -B -q package -DskipTests
FROM tomcat:10.1-jre21-temurin
COPY --from=build /app/target/finance-console.war /usr/local/tomcat/webapps/ROOT.war
