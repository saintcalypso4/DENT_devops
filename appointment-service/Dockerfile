FROM eclipse-temurin:17-jdk-alpine AS builder
WORKDIR /app

RUN apk add --no-cache curl ca-certificates && \
    mkdir -p lib && \
    curl -fsSL -o lib/postgresql.jar https://repo1.maven.org/maven2/org/postgresql/postgresql/42.7.4/postgresql-42.7.4.jar && \
    curl -fsSL -o lib/json.jar https://repo1.maven.org/maven2/org/json/json/20240303/json-20240303.jar

COPY src/ ./src/
RUN javac -cp "lib/*" -d bin src/AppointmentService.java

FROM eclipse-temurin:17-jre-alpine AS runtime
WORKDIR /app

COPY --from=builder /app/bin ./bin
COPY --from=builder /app/lib ./lib

EXPOSE 8083

CMD ["java", "-cp", "bin:lib/*", "AppointmentService"]