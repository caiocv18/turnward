# One image for the two roles: SPRING_PROFILES_ACTIVE picks api or worker. The app is made of every module, so the
# context is the root of the repository: docker build -f turnward-app/Dockerfile .
#
# Both bases are pinned by digest: a tag that is published again reaches the image only through a commit here. The price
# is that a security fix of the base needs that commit too, and nothing in this repository tells when one is out.

# The jar is the same for every platform, so this stage runs on the builder's own and compiles once
FROM --platform=$BUILDPLATFORM eclipse-temurin:25.0.5.1_2-jdk-alpine-3.24@sha256:22edbb1021420ae6e248519d1af07577742314d67d4c60fcbb2e285b7e47fa78 AS build
WORKDIR /build
COPY . .
# Maven and every dependency come from the mirror named in .mvn/. The first loop only downloads Maven: the wrapper gives
# up on the first error, and Maven itself tries again. The tests run in ci.yml
RUN --mount=type=cache,target=/root/.m2 \
    for wait in 5 10 20 30 0; do ./mvnw --version && break; sleep "$wait"; done; \
    ./mvnw -B -ntp -Dmaven.test.skip=true package

# No RUN from here on: the arm64 image is put together on an amd64 runner, without emulation. images.yml refuses one
FROM eclipse-temurin:25.0.5.1_2-jre-alpine-3.24@sha256:69c2a26e9894016e274c880fa542956d005b3755f84db765145185e87405bd89
WORKDIR /app
# Root owns the jar and the process does not run as root, so it can read the jar and never rewrite it
COPY --from=build /build/turnward-app/target/turnward-app-*.jar app.jar
EXPOSE 8080
USER 10001
# java is process 1 and gets the SIGTERM of docker stop. It reads its own flags from JDK_JAVA_OPTIONS
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
