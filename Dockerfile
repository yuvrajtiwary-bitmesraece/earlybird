# syntax=docker/dockerfile:1
#
# EarlyBird's production image (spec section 10). Built in CI only: the laptop doesn't run Docker.
#
# The jar is built before this, outside Docker, by the CI or deploy step that has Maven's dependency cache (issue #153):
# building it in here downloaded every dependency again from Maven Central, which rate-limits GitHub's shared runners
# and turned CI and deploys red (issue #49). So no Maven runs in here and nothing is downloaded.
#
# Stage 1 splits that jar into Spring Boot's layers. It runs on the build machine's own architecture ($BUILDPLATFORM):
# a jar is the same everywhere. Stage 2 is the small runtime image, one per target architecture (amd64 for Render,
# arm64 for Oracle later).

FROM --platform=$BUILDPLATFORM eclipse-temurin:25-jre AS layers
WORKDIR /src
COPY target/earlybird.jar earlybird.jar
RUN java -Djarmode=tools -jar earlybird.jar extract --layers --destination extracted

FROM eclipse-temurin:25-jre
# The commit this image was built from, shown on /actuator/info. deploy.yml passes it; other builds say dev.
ARG GIT_COMMIT=dev
RUN groupadd --system earlybird && useradd --system --gid earlybird --home-dir /app --no-create-home earlybird
WORKDIR /app
# Boot's layers, least to most often changed, so a code change ships only the last small layer.
COPY --from=layers /src/extracted/dependencies/ ./
COPY --from=layers /src/extracted/spring-boot-loader/ ./
COPY --from=layers /src/extracted/snapshot-dependencies/ ./
COPY --from=layers /src/extracted/application/ ./
USER earlybird

# Sized for Render's free instance: 512 MB and a tenth of a CPU (spec section 4). TieredStopAtLevel=1 keeps
# only the quick JIT compiler: less compiling on a tenth of a CPU.
# Memory (issue #63): production uses ~120 MB outside the heap, so the heap gets 40% (~205 MB, over 3x what it holds
# after a collection) and native buffers 64 MB, keeping the whole process well under 512 MB; above that Render kills
# it without a word. MALLOC_ARENA_MAX stops glibc from giving busy threads malloc arenas of their own.
# The flight recorder counts socket bytes by peer (issue #247, one event type): 2 MB of buffers instead of its 10.
ENV GIT_COMMIT=${GIT_COMMIT} \
    SPRING_PROFILES_ACTIVE=prod \
    MALLOC_ARENA_MAX=2 \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=40 -XX:MaxDirectMemorySize=64m -XX:+UseSerialGC -XX:MaxMetaspaceSize=160m -XX:ReservedCodeCacheSize=48m -Xss512k -XX:+ExitOnOutOfMemoryError -XX:TieredStopAtLevel=1 -XX:FlightRecorderOptions=memorysize=2m"
EXPOSE 8080
# Render sets PORT; application.yml binds server.port to it. Native access is for Kafka's zstd library.
# Boot's extract keeps the uber jar's name, so the application layer holds earlybird.jar (pom.xml's finalName).
ENTRYPOINT ["java", "--enable-native-access=ALL-UNNAMED", "-jar", "earlybird.jar"]
