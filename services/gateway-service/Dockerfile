FROM node:24-alpine AS frontend
WORKDIR /frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN --mount=type=cache,id=petcare-npm,sharing=locked,target=/root/.npm npm ci --prefer-offline --fetch-timeout=60000 --fetch-retries=1
COPY frontend/ ./
RUN npm run build

FROM maven:3.9-eclipse-temurin-25-alpine AS gateway
WORKDIR /workspace
COPY services/gateway-service/pom.xml ./
COPY services/gateway-service/src ./src
RUN --mount=type=cache,id=petcare-maven,sharing=locked,target=/root/.m2/repository mvn -B -Dmaven.test.skip=true package

FROM eclipse-temurin:25-jre-alpine
WORKDIR /app
COPY --from=gateway /workspace/target/gateway-service-*.jar ./app.jar
COPY --from=frontend /frontend/dist ./public
USER 65534:65534
EXPOSE 8080
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75"
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
