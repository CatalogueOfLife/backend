# The ChecklistBank matching server (WsMatchingServer) of one release, data included: the GBIF compatible
# /match/gbif with fuzzy matching and id lookups, and /match/nameusage. It needs no database.
#
# The build context is a directory prepared by the Jenkinsfile next to this file, or by hand:
#   app.jar   the shaded webservice jar (webservice/target/webservice-<version>.jar)
#   data/     what matchingServerBuild wrote: nidx/, <datasetKey>/ and sources/
#
#   docker build -f matching-server/Dockerfile --build-arg DATASET_KEY=317069 -t clb-matching <context>
#
# A JDK, not a JRE: chronicle map, behind the names index, compiles classes at runtime and needs jdk.compiler.
FROM eclipse-temurin:25-jdk

ARG DATASET_KEY
ARG GBIF_CHECKLIST_KEY=7ddf754f-d193-4cc9-b351-99906754a03b
ARG APP_VERSION=unknown
RUN test -n "$DATASET_KEY" || (echo "DATASET_KEY build arg missing" && false)

ENV DATASET_KEY=${DATASET_KEY} \
    GBIF_CHECKLIST_KEY=${GBIF_CHECKLIST_KEY} \
    APP_VERSION=${APP_VERSION} \
    JAVA_OPTS="-Xms1g -Xmx4g -XX:+UseZGC"

LABEL org.opencontainers.image.title="clb-matching" \
      org.opencontainers.image.description="ChecklistBank matching server of dataset ${DATASET_KEY}" \
      org.opencontainers.image.version="${APP_VERSION}" \
      org.opencontainers.image.source="https://github.com/CatalogueOfLife/backend"

RUN apt-get update \
 && apt-get install -y --no-install-recommends curl \
 && rm -rf /var/lib/apt/lists/*

# the ubuntu base ships a stock "ubuntu" account on 1000:1000, so free that up before claiming it
RUN userdel -r ubuntu 2>/dev/null || true; \
    groupadd -r matching -g 1000 && useradd -r -g matching -u 1000 -m matching && \
    mkdir -p /data/upload && chown -R matching:matching /data

WORKDIR /app
COPY --chown=matching:matching app.jar /app/app.jar
COPY --chown=matching:matching config.yml /app/config.yml
COPY --chown=matching:matching data/ /data/matching/

USER matching
# 8080 = API, 8081 = dropwizard admin (healthcheck, metrics)
EXPOSE 8080 8081
HEALTHCHECK --interval=30s --timeout=5s --start-period=120s CMD curl -fsS http://localhost:8081/healthcheck || exit 1

# The shaded jar's Main-Class is WsServer, so the matching server is named explicitly. As the jar is not started with
# -jar its manifest grants nothing, so the module flags of deploy's jvm.args are all given here.
# The dataset and checklist key come in as dropwizard overrides, so one config.yml serves every release.
CMD exec java $JAVA_OPTS \
    --enable-native-access=ALL-UNNAMED \
    --sun-misc-unsafe-memory-access=allow \
    --add-opens=java.base/java.lang=ALL-UNNAMED \
    --add-opens=java.base/java.lang.reflect=ALL-UNNAMED \
    --add-opens=java.base/java.io=ALL-UNNAMED \
    --add-opens=java.base/java.util=ALL-UNNAMED \
    --add-opens=java.base/sun.nio.ch=ALL-UNNAMED \
    --add-opens=jdk.compiler/com.sun.tools.javac=ALL-UNNAMED \
    --add-opens=jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED \
    -Dchronicle.analytics.disable=true \
    -Ddw.matchingDatasetKey=$DATASET_KEY \
    -Ddw.gbifChecklistKey=$GBIF_CHECKLIST_KEY \
    -cp /app/app.jar life.catalogue.WsMatchingServer server /app/config.yml
